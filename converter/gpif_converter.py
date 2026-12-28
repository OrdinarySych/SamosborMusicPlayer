from __future__ import annotations

from pathlib import Path
import struct
import xml.etree.ElementTree as ET
from zipfile import ZipFile

from instruments import (
    INSTRUMENT_PROFILES,
    RawNote,
    clean_and_convert_notes,
    compute_duration_ms,
    find_best_global_transpose,
)
from midi_converter import TrackInfo, classify_track, parse_map_spec

_SECTOR_SIZE = 4096

_NOTE_VALUE_QUARTERS = {
    "Whole": 4.0,
    "Half": 2.0,
    "Quarter": 1.0,
    "Eighth": 0.5,
    "16th": 0.25,
    "32nd": 0.125,
    "64th": 0.0625,
    "128th": 0.03125,
}

_TEMPO_REF_QUARTERS = {
    1: 0.5,
    2: 1.0,
    3: 1.5,
    4: 2.0,
    5: 3.0,
}

_DYNAMIC_VELOCITY = {
    "PPP": 30,
    "PP": 45,
    "P": 60,
    "MP": 75,
    "MF": 90,
    "F": 105,
    "FF": 115,
    "FFF": 124,
}

_STEP_TO_PC = {
    "C": 0,
    "D": 2,
    "E": 4,
    "F": 5,
    "G": 7,
    "A": 9,
    "B": 11,
}

_ACCIDENTAL_OFFSET = {
    "": 0,
    "Natural": 0,
    "Sharp": 1,
    "Flat": -1,
    "DoubleSharp": 2,
    "DoubleFlat": -2,
    "#": 1,
    "b": -1,
}


def _decompress_bcfz(raw: bytes) -> bytes:
    if raw[:4] != b"BCFZ":
        raise ValueError(f"Expected BCFZ magic, got {raw[:4]!r}")
    expected_len = struct.unpack("<I", raw[4:8])[0]
    buf = raw[8:]
    bit_pos = 0
    total_bits = len(buf) * 8

    def read_bit() -> int:
        nonlocal bit_pos
        if bit_pos >= total_bits:
            return -1
        b = (buf[bit_pos >> 3] >> (7 - (bit_pos & 7))) & 1
        bit_pos += 1
        return b

    def read_bits(count: int) -> int:
        val = 0
        for _ in range(count):
            b = read_bit()
            if b < 0:
                break
            val = (val << 1) | b
        return val

    def read_bits_rev(count: int) -> int:
        val = 0
        for i in range(count):
            b = read_bit()
            if b < 0:
                break
            val |= b << i
        return val

    out = bytearray()
    while bit_pos < total_bits and len(out) < expected_len:
        flag = read_bit()
        if flag < 0:
            break
        if flag == 1:
            word_size = read_bits(4)
            offset = read_bits_rev(word_size)
            length = read_bits_rev(word_size)
            if offset <= 0:
                break
            src_start = len(out) - offset
            if src_start < 0:
                break
            for i in range(length):
                out.append(out[src_start + i])
        else:
            length = read_bits_rev(2)
            for _ in range(length):
                byte_val = read_bits(8)
                out.append(byte_val & 0xFF)
    return bytes(out)


def _extract_gpif_from_bcfs(bcfs: bytes) -> str:
    if bcfs[:4] != b"BCFS":
        raise ValueError(f"Expected BCFS magic inside GPX, got {bcfs[:4]!r}")
    body = bcfs[4:]
    num_sectors = len(body) // _SECTOR_SIZE
    for s_idx in range(num_sectors):
        off = s_idx * _SECTOR_SIZE
        entry_type = struct.unpack("<I", body[off:off + 4])[0]
        if entry_type != 2:
            continue
        raw_name = body[off + 4:off + 131]
        name = raw_name.split(b"\x00", 1)[0].decode("utf-8", errors="replace")
        if name.lower().endswith("score.gpif"):
            file_size = struct.unpack("<I", body[off + 140:off + 144])[0]
            content = bytearray()
            ptr = off + 148
            while ptr + 4 <= off + _SECTOR_SIZE:
                blk = struct.unpack("<I", body[ptr:ptr + 4])[0]
                if blk == 0:
                    break
                boff = blk * _SECTOR_SIZE
                content.extend(body[boff:boff + _SECTOR_SIZE])
                ptr += 4
            return bytes(content[:file_size]).decode("utf-8", errors="replace")
    raise RuntimeError("score.gpif not found inside GPX BCFS container")


def extract_gpif_xml(path: Path) -> str:
    raw = path.read_bytes()
    if raw[:2] == b"PK":
        with ZipFile(path, "r") as zf:
            names = zf.namelist()
            target = None
            for cand in ("Content/score.gpif", "score.gpif"):
                if cand in names:
                    target = cand
                    break
            if target is None:
                for n in names:
                    if n.lower().endswith("score.gpif"):
                        target = n
                        break
            if target is None:
                raise RuntimeError(f"score.gpif not found inside GP archive: {path.name}")
            return zf.read(target).decode("utf-8", errors="replace")
    if raw[:4] == b"BCFZ":
        return _extract_gpif_from_bcfs(_decompress_bcfz(raw))
    if raw[:4] == b"BCFS":
        return _extract_gpif_from_bcfs(raw)
    raise ValueError(f"Unsupported GPX/GP container header {raw[:4]!r} in {path.name}")


def _parse_tempo_automations(root: ET.Element) -> tuple[float, dict[int, list[tuple[float, float]]]]:
    """
    Returns (initial_bpm, {bar_index: [(position_ratio, quarter_bpm), ...]}).
    """
    by_bar: dict[int, list[tuple[float, float]]] = {}
    initial_bpm = 120.0
    found_any = False

    for auto in root.findall("./MasterTrack/Automations/Automation"):
        if (auto.findtext("Type") or "").strip() != "Tempo":
            continue
        bar_idx = int((auto.findtext("Bar") or "0").strip())
        pos_ratio = float((auto.findtext("Position") or "0").strip())
        val_parts = (auto.findtext("Value") or "").strip().split()
        if not val_parts:
            continue
        raw_bpm = float(val_parts[0])
        ref_code = int(val_parts[1]) if len(val_parts) > 1 and val_parts[1].isdigit() else 2
        q_mult = _TEMPO_REF_QUARTERS.get(ref_code, 1.0)
        q_bpm = raw_bpm * q_mult
        if q_bpm <= 0:
            continue
        by_bar.setdefault(bar_idx, []).append((pos_ratio, q_bpm))
        if not found_any:
            initial_bpm = q_bpm
            found_any = True

    for bar_idx in by_bar:
        by_bar[bar_idx].sort(key=lambda pair: pair[0])
    return round(initial_bpm, 1), by_bar


def _expand_master_bars(master_bars: list[ET.Element]) -> list[int]:
    n = len(master_bars)
    if n == 0:
        return []
    order: list[int] = []
    idx = 0
    repeat_start = 0
    repeat_count = 0
    safety = max(300, n * 8)

    while idx < n and len(order) < safety:
        mb = master_bars[idx]
        rep = mb.find("Repeat")
        if rep is not None and rep.attrib.get("start", "").lower() == "true":
            if repeat_start != idx:
                repeat_start = idx
                repeat_count = 0

        alt_text = (mb.findtext("AlternateEndings") or "").strip()
        if alt_text:
            allowed = {int(tok) for tok in alt_text.split() if tok.isdigit()}
            pass_num = repeat_count + 1
            if allowed and pass_num not in allowed:
                idx += 1
                continue

        order.append(idx)

        if rep is not None and rep.attrib.get("end", "").lower() == "true":
            total_plays = int(rep.attrib.get("count", "2") or "2")
            max_repeats = max(0, total_plays - 1)
            if repeat_count < max_repeats:
                repeat_count += 1
                idx = repeat_start
                continue
            repeat_count = 0
            repeat_start = idx + 1

        idx += 1
    return order


def _parse_time_sig_quarters(mb: ET.Element) -> float:
    ts_text = (mb.findtext("Time") or "4/4").strip()
    if "/" in ts_text:
        num_s, den_s = ts_text.split("/", 1)
        try:
            num = max(1, int(num_s))
            den = max(1, int(den_s))
            return num * (4.0 / den)
        except ValueError:
            pass
    return 4.0


def _rhythm_quarters(rhythm_el: ET.Element | None) -> float:
    if rhythm_el is None:
        return 1.0
    note_val = (rhythm_el.findtext("NoteValue") or "Quarter").strip()
    q = _NOTE_VALUE_QUARTERS.get(note_val, 1.0)
    dot = rhythm_el.find("AugmentationDot")
    if dot is not None:
        dot_count = int(dot.attrib.get("count", "1") or "1")
        if dot_count == 1:
            q *= 1.5
        elif dot_count >= 2:
            q *= 1.75
    tup = rhythm_el.find("PrimaryTuplet")
    if tup is not None:
        num = int(tup.attrib.get("num", "1") or "1")
        den = int(tup.attrib.get("den", "1") or "1")
        if num > 0 and den > 0:
            q *= den / num
    return max(0.03125, q)


def _track_staff_counts(tracks: list[ET.Element], num_bars_per_mb: int) -> list[int]:
    counts: list[int] = []
    for tr in tracks:
        staves = tr.findall("./Staves/Staff")
        if staves:
            counts.append(len(staves))
        else:
            inst_ref = ""
            inst_el = tr.find("Instrument")
            if inst_el is not None:
                inst_ref = (inst_el.attrib.get("ref") or "").lower()
            grand = tr.findtext("./EnableGrandStaff") or ""
            if grand.lower() == "true" or inst_ref.endswith("-gs"):
                counts.append(2)
            else:
                counts.append(1)

    if sum(counts) == num_bars_per_mb:
        return counts
    if len(tracks) > 0 and num_bars_per_mb % len(tracks) == 0:
        each = num_bars_per_mb // len(tracks)
        return [each] * len(tracks)
    # Fallback: 1 staff per track, clamped by available bars
    return [1] * len(tracks)


def _is_percussion_track(tr: ET.Element) -> bool:
    ch = (tr.findtext("./GeneralMidi/PrimaryChannel") or "").strip()
    if ch == "9":
        return True
    iset_type = (tr.findtext("./InstrumentSet/Type") or "").lower()
    if "drum" in iset_type or "perc" in iset_type:
        return True
    inst_el = tr.find("Instrument")
    inst_ref = (inst_el.attrib.get("ref") or "").lower() if inst_el is not None else ""
    if "drum" in inst_ref or "perc" in inst_ref:
        return True
    name_low = (tr.findtext("Name") or "").lower()
    if any(k in name_low for k in ("drum", "percussion", "ударн", "барабан")):
        return True
    return False


def _extract_track_tuning(tr: ET.Element) -> tuple[list[int], int]:
    """Returns (tuning_pitches_list, capo_plus_transposition)."""
    tuning: list[int] = []
    for prop in tr.findall(".//Property[@name='Tuning']"):
        p_text = (prop.findtext("Pitches") or "").strip()
        if p_text:
            parsed = [int(tok) for tok in p_text.split() if tok.lstrip("-").isdigit()]
            if parsed:
                tuning = parsed
                break
    capo = 0
    for prop in tr.findall(".//Property[@name='CapoFret']"):
        val = (prop.findtext("Fret") or "").strip()
        if val.lstrip("-").isdigit():
            capo = int(val)
            break
    trans = 0
    tr_text = (tr.findtext("./PartSounding/TranspositionPitch") or "").strip()
    if tr_text.lstrip("-").isdigit():
        trans = int(tr_text)
    return tuning, capo + trans


def _extract_note_pitch(note_el: ET.Element, tuning: list[int], pitch_offset: int) -> int | None:
    props: dict[str, ET.Element] = {}
    for p in note_el.findall("./Properties/Property"):
        pname = p.attrib.get("name")
        if pname:
            props[pname] = p

    # Skip percussion hits & muted dead notes
    if "Element" in props:
        return None
    if "Muted" in props:
        return None

    # 1. Explicit MIDI number
    if "Midi" in props:
        num = (props["Midi"].findtext("Number") or "").strip()
        if num.lstrip("-").isdigit():
            return max(0, min(127, int(num)))

    # 2. Guitar fret + string + tuning
    if "Fret" in props and "String" in props and tuning:
        fret_s = (props["Fret"].findtext("Fret") or "").strip()
        str_s = (props["String"].findtext("String") or "").strip()
        if fret_s.lstrip("-").isdigit() and str_s.lstrip("-").isdigit():
            fret = int(fret_s)
            s_idx = int(str_s)
            if 0 <= s_idx < len(tuning):
                return max(0, min(127, tuning[s_idx] + fret + pitch_offset))

    # 3. ConcertPitch XML (GP7/8)
    if "ConcertPitch" in props:
        cp = props["ConcertPitch"].find("Pitch")
        if cp is not None:
            step = (cp.findtext("Step") or "").strip()
            acc = (cp.findtext("Accidental") or "").strip()
            oct_s = (cp.findtext("Octave") or "").strip()
            if step in _STEP_TO_PC and oct_s.lstrip("-").isdigit():
                midi = (int(oct_s) + 1) * 12 + _STEP_TO_PC[step] + _ACCIDENTAL_OFFSET.get(acc, 0)
                return max(0, min(127, midi))

    # 4. Tone + Octave (GP6 grand-staff piano/voice scores)
    if "Tone" in props and "Octave" in props:
        tone_s = (props["Tone"].findtext("Step") or "").strip()
        oct_s = (props["Octave"].findtext("Number") or "").strip()
        if tone_s.lstrip("-").isdigit() and oct_s.lstrip("-").isdigit():
            tone = int(tone_s)
            octave = int(oct_s)
            midi = octave * 12 + tone + pitch_offset
            return max(0, min(127, midi))

    return None


def parse_gpif_tracks(path: Path) -> tuple[list[TrackInfo], float]:
    xml_text = extract_gpif_xml(path)
    root = ET.fromstring(xml_text)

    initial_bpm, tempo_by_bar = _parse_tempo_automations(root)
    master_bars = root.findall("./MasterBars/MasterBar")
    track_els = root.findall("./Tracks/Track")
    if not master_bars or not track_els:
        return [], initial_bpm

    bars_by_id = {b.attrib.get("id"): b for b in root.findall("./Bars/Bar") if b.attrib.get("id") is not None}
    voices_by_id = {v.attrib.get("id"): v for v in root.findall("./Voices/Voice") if v.attrib.get("id") is not None}
    beats_by_id = {b.attrib.get("id"): b for b in root.findall("./Beats/Beat") if b.attrib.get("id") is not None}
    notes_by_id = {n.attrib.get("id"): n for n in root.findall("./Notes/Note") if n.attrib.get("id") is not None}
    rhythms_by_id = {r.attrib.get("id"): r for r in root.findall("./Rhythms/Rhythm") if r.attrib.get("id") is not None}

    first_bar_ids = (master_bars[0].findtext("Bars") or "").split()
    staff_counts = _track_staff_counts(track_els, len(first_bar_ids))

    # Build slice ranges mapping each track -> its staff indices in MasterBar/Bars
    track_staff_ranges: list[tuple[int, int]] = []
    cursor = 0
    for cnt in staff_counts:
        track_staff_ranges.append((cursor, cursor + cnt))
        cursor += cnt

    order = _expand_master_bars(master_bars)
    bar_start_ms: list[float] = []
    bar_bpm: list[float] = []
    cur_bpm = initial_bpm
    cur_ms = 0.0
    for mb_idx in order:
        autos = tempo_by_bar.get(mb_idx)
        if autos:
            cur_bpm = autos[-1][1]
            # Prefer automation at bar start if present
            for pos_ratio, q_bpm in autos:
                if pos_ratio <= 0.01:
                    cur_bpm = q_bpm
        bar_start_ms.append(cur_ms)
        bar_bpm.append(cur_bpm)
        mb_quarters = _parse_time_sig_quarters(master_bars[mb_idx])
        cur_ms += mb_quarters * (60_000.0 / cur_bpm)

    result: list[TrackInfo] = []
    for t_idx, tr in enumerate(track_els):
        if _is_percussion_track(tr):
            continue
        t_name = (tr.findtext("Name") or "").strip()
        prog_s = (tr.findtext("./GeneralMidi/Program") or "0").strip()
        program = int(prog_s) if prog_s.isdigit() else 0
        ch_s = (tr.findtext("./GeneralMidi/PrimaryChannel") or str(t_idx)).strip()
        ch_num = int(ch_s) if ch_s.isdigit() else t_idx
        tuning, pitch_offset = _extract_track_tuning(tr)
        s_start, s_end = track_staff_ranges[t_idx]

        notes: list[RawNote] = []
        active_by_key: dict[tuple[int, int, int], int] = {}

        for step_i, mb_idx in enumerate(order):
            mb = master_bars[mb_idx]
            mb_bar_ids = (mb.findtext("Bars") or "").split()
            m_base_ms = bar_start_ms[step_i]
            ms_per_quarter = 60_000.0 / bar_bpm[step_i]

            for staff_pos in range(s_start, min(s_end, len(mb_bar_ids))):
                bar_el = bars_by_id.get(mb_bar_ids[staff_pos])
                if bar_el is None:
                    continue
                voice_ids = (bar_el.findtext("Voices") or "").split()
                for v_idx, vid in enumerate(voice_ids):
                    if vid == "-1":
                        continue
                    voice_el = voices_by_id.get(vid)
                    if voice_el is None:
                        continue
                    beat_ids = (voice_el.findtext("Beats") or "").split()
                    cursor_q = 0.0
                    for bid in beat_ids:
                        beat_el = beats_by_id.get(bid)
                        if beat_el is None:
                            continue
                        r_el = beat_el.find("Rhythm")
                        r_ref = r_el.attrib.get("ref") if r_el is not None else None
                        dur_q = _rhythm_quarters(rhythms_by_id.get(r_ref) if r_ref is not None else None)

                        b_start_ms = int(round(m_base_ms + cursor_q * ms_per_quarter))
                        b_dur_ms = max(45, int(round(dur_q * ms_per_quarter)))
                        dyn = (beat_el.findtext("Dynamic") or "MF").strip().upper()
                        vel = _DYNAMIC_VELOCITY.get(dyn, 92)

                        note_ids_text = (beat_el.findtext("Notes") or "").strip()
                        if note_ids_text:
                            for nid in note_ids_text.split():
                                note_el = notes_by_id.get(nid)
                                if note_el is None:
                                    continue
                                pitch = _extract_note_pitch(note_el, tuning, pitch_offset)
                                if pitch is None:
                                    continue
                                tie_el = note_el.find("Tie")
                                is_tie_dest = tie_el is not None and tie_el.attrib.get("destination", "").lower() == "true"
                                key = (staff_pos, v_idx, pitch)
                                if is_tie_dest and key in active_by_key:
                                    prev_i = active_by_key[key]
                                    prev = notes[prev_i]
                                    notes[prev_i] = RawNote(
                                        start_ms=prev.start_ms,
                                        end_ms=max(prev.end_ms, b_start_ms + b_dur_ms),
                                        midi_note=prev.midi_note,
                                        velocity=prev.velocity,
                                    )
                                else:
                                    notes.append(RawNote(start_ms=b_start_ms, end_ms=b_start_ms + b_dur_ms, midi_note=pitch, velocity=vel))
                                    active_by_key[key] = len(notes) - 1

                        cursor_q += dur_q

        if notes:
            result.append(TrackInfo(index=t_idx, name=t_name, program=program, channels={ch_num}, notes=notes))

    return result, initial_bpm


def inspect_gpif(path: Path) -> None:
    tracks, bpm = parse_gpif_tracks(path)
    print(f"GPIF ({path.suffix.upper()}): {path.name} | BPM: {bpm} | playable tracks: {len(tracks)}")
    for t in tracks:
        bucket = classify_track(t)
        print(
            f"  [{t.index}] name={t.name!r} prog={t.program} "
            f"notes={len(t.notes)} pitch={t.min_pitch}..{t.max_pitch} (avg {t.avg_pitch:.1f}) -> {bucket}"
        )


def convert_gpif_to_song(
    path: Path,
    title: str | None = None,
    transpose: int = 0,
    auto_key: bool = False,
    map_spec: str | None = None,
    max_poly: int | None = None,
    min_note_ms: int = 45,
) -> dict:
    tracks, bpm = parse_gpif_tracks(path)
    if not tracks:
        raise RuntimeError(f"No playable non-drum notes found in {path.name}")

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

    song_title = title.strip() if title and title.strip() else path.stem
    return {
        "version": 1,
        "title": song_title,
        "source": "gp",
        "bpm": bpm,
        "durationMs": compute_duration_ms(parts),
        "parts": parts,
    }
