from __future__ import annotations

from pathlib import Path
import guitarpro

from instruments import (
    INSTRUMENT_PROFILES,
    RawNote,
    clean_and_convert_notes,
    compute_duration_ms,
    find_best_global_transpose,
)
from midi_converter import TrackInfo, classify_track, parse_map_spec


def _expand_measure_order(headers: list) -> list[int]:
    """Expands Guitar Pro repeats & alternate endings into playback measure indices."""
    n = len(headers)
    if n == 0:
        return []
    order: list[int] = []
    idx = 0
    repeat_start = 0
    repeat_count = 0
    safety = max(200, n * 8)

    while idx < n and len(order) < safety:
        hdr = headers[idx]
        if getattr(hdr, "isRepeatOpen", False):
            if repeat_start != idx:
                repeat_start = idx
                repeat_count = 0

        alt = getattr(hdr, "repeatAlternative", 0) or 0
        if alt != 0:
            pass_num = repeat_count + 1
            if pass_num <= 16 and not (alt & (1 << (pass_num - 1))):
                idx += 1
                continue

        order.append(idx)

        rep_close = getattr(hdr, "repeatClose", 0) or 0
        if rep_close > 0:
            if repeat_count < rep_close:
                repeat_count += 1
                idx = repeat_start
                continue
            else:
                repeat_count = 0
                repeat_start = idx + 1

        idx += 1
    return order


def _measure_tempo_value(hdr) -> int | None:
    tempo_obj = getattr(hdr, "tempo", None)
    if tempo_obj is None:
        return None
    if isinstance(tempo_obj, (int, float)):
        return int(tempo_obj) if tempo_obj > 0 else None
    val = getattr(tempo_obj, "value", None)
    if isinstance(val, (int, float)) and val > 0:
        return int(val)
    return None


def _build_global_measure_timings(song: guitarpro.Song, order: list[int]) -> tuple[list[float], list[float], float]:
    """
    Computes start time (ms) and BPM for each playback step in `order`.
    Uses Guitar Pro quarterTime = 960 ticks per quarter note.
    """
    quarter_ticks = float(getattr(guitarpro.Duration, "quarterTime", 960))
    initial_bpm = float(song.tempo) if getattr(song, "tempo", 0) > 0 else 120.0
    cur_bpm = initial_bpm
    cur_ms = 0.0

    # Collect inline mix-table tempo changes from any track per measure
    inline_tempo: dict[tuple[int, int], float] = {}
    for tr in song.tracks:
        for m_idx, measure in enumerate(tr.measures):
            for voice in measure.voices:
                for beat in voice.beats:
                    mtc = getattr(getattr(beat, "effect", None), "mixTableChange", None)
                    t_change = getattr(mtc, "tempo", None) if mtc else None
                    if t_change is not None and getattr(t_change, "value", 0) > 0:
                        inline_tempo[(m_idx, beat.start)] = float(t_change.value)

    step_start_ms: list[float] = []
    step_bpm: list[float] = []

    for m_idx in order:
        hdr = song.measureHeaders[m_idx]
        hdr_bpm = _measure_tempo_value(hdr)
        if hdr_bpm is not None and hdr_bpm > 0:
            cur_bpm = float(hdr_bpm)

        step_start_ms.append(cur_ms)
        step_bpm.append(cur_bpm)

        # Measure duration in ticks from time signature
        ts = hdr.timeSignature
        num = int(getattr(ts, "numerator", 4) or 4)
        denom_val = int(getattr(getattr(ts, "denominator", None), "value", 4) or 4)
        measure_ticks = num * (quarter_ticks * 4.0 / denom_val)

        # Check if measure contains an inline tempo change near its start
        m_start_tick = int(getattr(hdr, "start", 0) or 0)
        for (tm_idx, t_tick), t_val in inline_tempo.items():
            if tm_idx == m_idx and t_tick <= m_start_tick + 10:
                cur_bpm = t_val
                step_bpm[-1] = cur_bpm

        cur_ms += (measure_ticks / quarter_ticks) * (60_000.0 / cur_bpm)

    return step_start_ms, step_bpm, initial_bpm


def parse_gp_tracks(gp_path: Path) -> tuple[list[TrackInfo], float]:
    song = guitarpro.parse(str(gp_path))
    order = _expand_measure_order(song.measureHeaders)
    if not order:
        return [], float(getattr(song, "tempo", 120) or 120)

    step_start_ms, step_bpm, initial_bpm = _build_global_measure_timings(song, order)
    quarter_ticks = float(getattr(guitarpro.Duration, "quarterTime", 960))

    tracks: list[TrackInfo] = []
    for t_idx, tr in enumerate(song.tracks):
        if getattr(tr, "isPercussionTrack", False):
            continue
        ch = getattr(tr, "channel", None)
        ch_num = int(getattr(ch, "channel", t_idx) or t_idx)
        program = int(getattr(ch, "instrument", 24) or 0)
        offset = int(getattr(tr, "offset", 0) or 0)
        tuning_by_string = {i + 1: int(s.value) for i, s in enumerate(tr.strings)}

        notes: list[RawNote] = []
        # Map (voice_idx, string_num) -> index in `notes` for ties
        active_by_string: dict[tuple[int, int], int] = {}

        for step_i, m_idx in enumerate(order):
            if m_idx >= len(tr.measures):
                continue
            measure = tr.measures[m_idx]
            hdr = song.measureHeaders[m_idx]
            m_start_tick = int(getattr(hdr, "start", 0) or 0)
            m_base_ms = step_start_ms[step_i]
            bpm = step_bpm[step_i]
            ms_per_tick = 60_000.0 / (bpm * quarter_ticks)

            for v_idx, voice in enumerate(measure.voices):
                for beat in voice.beats:
                    if getattr(beat, "status", None) == guitarpro.BeatStatus.rest or not beat.notes:
                        continue
                    rel_ticks = max(0, int(beat.start) - m_start_tick)
                    b_start_ms = int(round(m_base_ms + rel_ticks * ms_per_tick))
                    b_dur_ticks = max(60, int(beat.duration.time))
                    b_dur_ms = max(45, int(round(b_dur_ticks * ms_per_tick)))

                    for note in beat.notes:
                        n_type = getattr(note, "type", guitarpro.NoteType.normal)
                        if n_type == guitarpro.NoteType.dead:
                            continue
                        s_key = (v_idx, int(note.string))
                        if n_type == guitarpro.NoteType.tie:
                            prev_i = active_by_string.get(s_key)
                            if prev_i is not None:
                                prev = notes[prev_i]
                                notes[prev_i] = RawNote(
                                    start_ms=prev.start_ms,
                                    end_ms=max(prev.end_ms, b_start_ms + b_dur_ms),
                                    midi_note=prev.midi_note,
                                    velocity=prev.velocity,
                                )
                            continue

                        base_tune = tuning_by_string.get(int(note.string))
                        if base_tune is None:
                            continue
                        midi_pitch = max(0, min(127, base_tune + int(note.value) + offset))
                        vel = max(1, min(127, int(getattr(note, "velocity", 95) or 95)))
                        notes.append(RawNote(start_ms=b_start_ms, end_ms=b_start_ms + b_dur_ms, midi_note=midi_pitch, velocity=vel))
                        active_by_string[s_key] = len(notes) - 1

        if notes:
            tracks.append(TrackInfo(index=t_idx, name=str(tr.name or "").strip(), program=program, channels={ch_num}, notes=notes))

    return tracks, round(initial_bpm, 1)


def inspect_gp(gp_path: Path) -> None:
    tracks, bpm = parse_gp_tracks(gp_path)
    print(f"Guitar Pro: {gp_path.name} | BPM: {bpm} | playable tracks: {len(tracks)}")
    for t in tracks:
        bucket = classify_track(t)
        print(
            f"  [{t.index}] name={t.name!r} prog={t.program} "
            f"notes={len(t.notes)} pitch={t.min_pitch}..{t.max_pitch} (avg {t.avg_pitch:.1f}) -> {bucket}"
        )


def convert_gp_to_song(
    gp_path: Path,
    title: str | None = None,
    transpose: int = 0,
    auto_key: bool = False,
    map_spec: str | None = None,
    max_poly: int | None = None,
    min_note_ms: int = 45,
) -> dict:
    tracks, bpm = parse_gp_tracks(gp_path)
    if not tracks:
        raise RuntimeError(f"No playable non-drum notes found in Guitar Pro file: {gp_path}")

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
            parts.append({"id": inst, "name": prof.name, "instrument": inst, "baseMidi": prof.base_midi, "notes": events})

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
        parts.append({"id": "solo", "name": "Соло (все)", "instrument": "guitar", "baseMidi": INSTRUMENT_PROFILES["guitar"].base_midi, "notes": solo_events})

    song_title = title.strip() if title and title.strip() else gp_path.stem
    return {
        "version": 1,
        "title": song_title,
        "source": "gp",
        "bpm": bpm,
        "durationMs": compute_duration_ms(parts),
        "parts": parts,
    }
