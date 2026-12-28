from __future__ import annotations

from dataclasses import dataclass, field
import io
from pathlib import Path
import struct
import mido

from instruments import (
    INSTRUMENT_PROFILES,
    RawNote,
    clean_and_convert_notes,
    compute_duration_ms,
    find_best_global_transpose,
)


@dataclass
class TrackInfo:
    index: int
    name: str
    program: int
    channels: set[int] = field(default_factory=set)
    notes: list[RawNote] = field(default_factory=list)

    @property
    def avg_pitch(self) -> float:
        return sum(n.midi_note for n in self.notes) / len(self.notes) if self.notes else 0.0

    @property
    def min_pitch(self) -> int:
        return min((n.midi_note for n in self.notes), default=0)

    @property
    def max_pitch(self) -> int:
        return max((n.midi_note for n in self.notes), default=0)


def _build_tempo_map(mid: mido.MidiFile) -> list[tuple[int, int, float]]:
    """Returns sorted list of (tick, tempo_us, ms_at_tick)."""
    raw: list[tuple[int, int]] = []
    for track in mid.tracks:
        tick = 0
        for msg in track:
            tick += msg.time
            if msg.type == "set_tempo":
                raw.append((tick, msg.tempo))
    raw.sort(key=lambda item: item[0])

    ppq = mid.ticks_per_beat or 480
    tempo_map: list[tuple[int, int, float]] = [(0, 500_000, 0.0)]
    cur_tick = 0
    cur_tempo = 500_000
    cur_ms = 0.0

    for tick, tempo in raw:
        if tick > cur_tick:
            cur_ms += ((tick - cur_tick) * cur_tempo) / (ppq * 1000.0)
            cur_tick = tick
        cur_tempo = tempo
        if tempo_map[-1][0] == tick:
            tempo_map[-1] = (tick, cur_tempo, cur_ms)
        else:
            tempo_map.append((tick, cur_tempo, cur_ms))
    return tempo_map


def _tick_to_ms(tick: int, tempo_map: list[tuple[int, int, float]], ppq: int) -> int:
    last_tick, last_tempo, last_ms = tempo_map[0]
    for tp_tick, tp_tempo, tp_ms in tempo_map[1:]:
        if tp_tick > tick:
            break
        last_tick, last_tempo, last_ms = tp_tick, tp_tempo, tp_ms
    ms = last_ms + ((tick - last_tick) * last_tempo) / (ppq * 1000.0)
    return max(0, int(round(ms)))


def _read_vlq(data: bytes, pos: int, end: int) -> tuple[int, int]:
    val = 0
    for _ in range(4):
        if pos >= end:
            raise EOFError("Truncated VLQ")
        b = data[pos]
        pos += 1
        val = (val << 7) | (b & 0x7F)
        if not (b & 0x80):
            return val, pos
    return val, pos


def _parse_smf_track_tolerant(track_bytes: bytes) -> mido.MidiTrack:
    track = mido.MidiTrack()
    pos = 0
    end = len(track_bytes)
    running_status = 0

    while pos < end:
        try:
            delta, pos = _read_vlq(track_bytes, pos, end)
            if pos >= end:
                break
            status = track_bytes[pos]
            if status & 0x80:
                pos += 1
                if status < 0xF0:
                    running_status = status
            else:
                if running_status == 0:
                    pos += 1
                    continue
                status = running_status

            if status == 0xFF:
                if pos >= end:
                    break
                meta_type = track_bytes[pos]
                pos += 1
                length, pos = _read_vlq(track_bytes, pos, end)
                payload = track_bytes[pos:min(end, pos + length)]
                pos += length
                if meta_type == 0x2F:
                    break
                if meta_type == 0x51 and len(payload) >= 3:
                    tempo = (payload[0] << 16) | (payload[1] << 8) | payload[2]
                    if tempo > 0:
                        track.append(mido.MetaMessage("set_tempo", tempo=tempo, time=delta))
                        continue
                elif meta_type == 0x03:
                    name = payload.decode("latin-1", errors="ignore").strip()
                    track.append(mido.MetaMessage("track_name", name=name, time=delta))
                    continue
                track.append(mido.MetaMessage("end_of_track", time=delta)) if False else None
                if delta > 0:
                    # Preserve timing delta using a harmless no-op meta message when skipping unknown events
                    track.append(mido.MetaMessage("text", text="", time=delta))
            elif status in (0xF0, 0xF7):
                length, pos = _read_vlq(track_bytes, pos, end)
                pos += length
                if delta > 0:
                    track.append(mido.MetaMessage("text", text="", time=delta))
            else:
                event_type = status & 0xF0
                ch = status & 0x0F
                if event_type in (0x80, 0x90, 0xA0, 0xB0, 0xE0):
                    if pos + 2 > end:
                        break
                    d1 = track_bytes[pos] & 0x7F
                    d2 = track_bytes[pos + 1] & 0x7F
                    pos += 2
                    if event_type == 0x80:
                        track.append(mido.Message("note_off", channel=ch, note=d1, velocity=d2, time=delta))
                    elif event_type == 0x90:
                        track.append(mido.Message("note_on", channel=ch, note=d1, velocity=d2, time=delta))
                    elif delta > 0:
                        track.append(mido.MetaMessage("text", text="", time=delta))
                elif event_type in (0xC0, 0xD0):
                    if pos + 1 > end:
                        break
                    d1 = track_bytes[pos] & 0x7F
                    pos += 1
                    if event_type == 0xC0:
                        track.append(mido.Message("program_change", channel=ch, program=d1, time=delta))
                    elif delta > 0:
                        track.append(mido.MetaMessage("text", text="", time=delta))
                else:
                    if delta > 0:
                        track.append(mido.MetaMessage("text", text="", time=delta))
        except (EOFError, IndexError, ValueError):
            break
    return track


def _load_midi_tolerant(midi_path: Path) -> mido.MidiFile:
    data = midi_path.read_bytes()
    ppq = 480
    mthd_idx = data.find(b"MThd")
    if mthd_idx >= 0 and mthd_idx + 14 <= len(data):
        hdr_len = struct.unpack(">I", data[mthd_idx + 4:mthd_idx + 8])[0]
        if hdr_len >= 6:
            _fmt, _ntrks, div = struct.unpack(">HHH", data[mthd_idx + 8:mthd_idx + 14])
            if 0 < div < 0x8000:
                ppq = div

    # Find every MTrk chunk boundary directly from raw bytes to fix broken header lengths
    offsets: list[int] = []
    pos = 0
    while True:
        idx = data.find(b"MTrk", pos)
        if idx == -1:
            break
        offsets.append(idx)
        pos = idx + 4

    repaired = mido.MidiFile(ticks_per_beat=ppq)
    recovered_count = 0
    for i, idx in enumerate(offsets):
        start = idx + 8
        stop = offsets[i + 1] if i + 1 < len(offsets) else len(data)
        if start >= stop:
            continue
        raw_track = data[start:stop]

        # Try strict mido parsing on the isolated track first
        parsed_track: mido.MidiTrack | None = None
        eot_suffix = b"" if raw_track.endswith(b"\xff\x2f\x00") else b"\x00\xff\x2f\x00"
        candidate = raw_track + eot_suffix
        synth = b"MThd\x00\x00\x00\x06\x00\x01\x00\x01" + struct.pack(">H", ppq) + b"MTrk" + struct.pack(">I", len(candidate)) + candidate
        try:
            single = mido.MidiFile(file=io.BytesIO(synth), clip=True)
            if single.tracks:
                parsed_track = single.tracks[0]
        except Exception:
            parsed_track = None

        if parsed_track is None:
            parsed_track = _parse_smf_track_tolerant(raw_track)
            recovered_count += 1

        repaired.tracks.append(parsed_track)

    print(
        f"Loaded damaged MIDI via tolerant recovery: {midi_path.name} "
        f"(tracks={len(repaired.tracks)}, tolerant_tracks={recovered_count}, ppq={ppq})"
    )
    return repaired


def _load_midi_file(midi_path: Path) -> mido.MidiFile:
    try:
        return mido.MidiFile(str(midi_path), clip=True)
    except (OSError, EOFError, ValueError, KeyError, IndexError):
        return _load_midi_tolerant(midi_path)


def parse_midi_tracks(midi_path: Path, include_drums: bool = False) -> tuple[list[TrackInfo], float]:
    mid = _load_midi_file(midi_path)
    ppq = mid.ticks_per_beat or 480
    tempo_map = _build_tempo_map(mid)
    bpm = round(60_000_000.0 / tempo_map[0][1], 1) if tempo_map else 120.0

    tracks: list[TrackInfo] = []
    for idx, track in enumerate(mid.tracks):
        tick = 0
        name = ""
        program = 0
        channels: set[int] = set()
        active: dict[tuple[int, int], tuple[int, int]] = {}
        notes: list[RawNote] = []

        for msg in track:
            tick += msg.time
            if msg.type == "track_name" and not name:
                name = str(msg.name).strip()
            elif msg.type == "program_change":
                if include_drums or msg.channel != 9:
                    program = msg.program
            elif msg.type in ("note_on", "note_off"):
                ch = msg.channel
                if not include_drums and ch == 9:
                    continue
                ms = _tick_to_ms(tick, tempo_map, ppq)
                key = (ch, msg.note)
                if msg.type == "note_on" and msg.velocity > 0:
                    channels.add(ch)
                    if key in active:
                        s_ms, s_vel = active.pop(key)
                        if ms - s_ms >= 25:
                            notes.append(RawNote(start_ms=s_ms, end_ms=ms, midi_note=msg.note, velocity=s_vel))
                    active[key] = (ms, msg.velocity)
                else:
                    started = active.pop(key, None)
                    if started is not None:
                        s_ms, s_vel = started
                        dur = max(45, ms - s_ms)
                        notes.append(RawNote(start_ms=s_ms, end_ms=s_ms + dur, midi_note=msg.note, velocity=s_vel))

        if notes:
            tracks.append(TrackInfo(index=idx, name=name, program=program, channels=channels, notes=notes))

    return tracks, bpm


def classify_track(track: TrackInfo) -> str:
    lower = track.name.lower()
    prog = track.program
    avg = track.avg_pitch

    if any(k in lower for k in ("bass", "бас")) or (32 <= prog <= 39) or avg < 48.0:
        return "bass"
    if any(k in lower for k in ("flute", "vocal", "melody", "lead", "sax", "violin", "флейт", "вокал", "мелод")) or (
        64 <= prog <= 79
    ) or avg >= 70.0:
        return "flute"
    if any(k in lower for k in ("piano", "keys", "organ", "synth", "epiano", "rhodes", "пианин", "клавиш")) or (
        0 <= prog <= 23
    ):
        return "piano"
    return "guitar"


def inspect_midi(midi_path: Path) -> None:
    tracks, bpm = parse_midi_tracks(midi_path)
    print(f"MIDI: {midi_path.name} | BPM: {bpm} | playable tracks: {len(tracks)}")
    for t in tracks:
        bucket = classify_track(t)
        print(
            f"  [{t.index}] name={t.name!r} prog={t.program} ch={sorted(t.channels)} "
            f"notes={len(t.notes)} pitch={t.min_pitch}..{t.max_pitch} (avg {t.avg_pitch:.1f}) -> {bucket}"
        )


def parse_map_spec(spec: str | None) -> dict[str, set[int]]:
    mapping: dict[str, set[int]] = {}
    if not spec:
        return mapping
    for chunk in spec.replace(";", ",").split():
        if "=" not in chunk:
            continue
        inst, idx_str = chunk.split("=", 1)
        inst = inst.strip().lower()
        if inst not in INSTRUMENT_PROFILES and inst != "solo":
            raise ValueError(f"Unknown instrument '{inst}'. Expected one of: bass, guitar, piano, flute, solo")
        indices = {int(x.strip()) for x in idx_str.split(",") if x.strip().isdigit()}
        if indices:
            mapping.setdefault(inst, set()).update(indices)
    return mapping


def convert_midi_to_song(
    midi_path: Path,
    title: str | None = None,
    transpose: int = 0,
    auto_key: bool = False,
    map_spec: str | None = None,
    max_poly: int | None = None,
    min_note_ms: int = 45,
) -> dict:
    tracks, bpm = parse_midi_tracks(midi_path)
    if not tracks:
        raise RuntimeError(f"No playable non-drum notes found in MIDI: {midi_path}")

    all_notes: list[RawNote] = []
    for t in tracks:
        all_notes.extend(t.notes)

    if auto_key:
        auto_shift = find_best_global_transpose((n.midi_note for n in all_notes), base_midi=42)
        transpose += auto_shift
        print(f"Auto-key shift: {auto_shift:+d} semitones (total transpose: {transpose:+d})")

    manual = parse_map_spec(map_spec)
    grouped: dict[str, list[RawNote]] = {k: [] for k in INSTRUMENT_PROFILES}
    if manual:
        by_idx = {t.index: t for t in tracks}
        for inst, indices in manual.items():
            if inst == "solo":
                continue
            for idx in indices:
                if idx in by_idx:
                    grouped[inst].extend(by_idx[idx].notes)
    else:
        for t in tracks:
            grouped[classify_track(t)].extend(t.notes)

    parts: list[dict] = []
    for inst in ("guitar", "bass", "flute", "piano"):
        raw = grouped.get(inst, [])
        if not raw:
            continue
        prof = INSTRUMENT_PROFILES[inst]
        poly = max_poly if max_poly is not None else prof.max_poly
        events = clean_and_convert_notes(
            raw,
            base_midi=prof.base_midi,
            transpose=transpose,
            max_poly=poly,
            min_note_ms=min_note_ms,
        )
        if events:
            parts.append(
                {
                    "id": inst,
                    "name": prof.name,
                    "instrument": inst,
                    "baseMidi": prof.base_midi,
                    "notes": events,
                }
            )

    # Always include combined solo arrangement
    solo_raw: list[RawNote] = []
    if "solo" in manual:
        by_idx = {t.index: t for t in tracks}
        for idx in manual["solo"]:
            if idx in by_idx:
                solo_raw.extend(by_idx[idx].notes)
    else:
        solo_raw = all_notes

    solo_events = clean_and_convert_notes(
        solo_raw,
        base_midi=INSTRUMENT_PROFILES["guitar"].base_midi,
        transpose=transpose,
        max_poly=max_poly if max_poly is not None else 4,
        min_note_ms=min_note_ms,
    )
    if solo_events:
        parts.append(
            {
                "id": "solo",
                "name": "Соло (все)",
                "instrument": "guitar",
                "baseMidi": INSTRUMENT_PROFILES["guitar"].base_midi,
                "notes": solo_events,
            }
        )

    song_title = title.strip() if title and title.strip() else midi_path.stem
    return {
        "version": 1,
        "title": song_title,
        "source": "midi",
        "bpm": bpm,
        "durationMs": compute_duration_ms(parts),
        "parts": parts,
    }
