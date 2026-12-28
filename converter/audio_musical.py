from __future__ import annotations

from pathlib import Path
import numpy as np

from instruments import RawNote

NOTE_NAMES = ["C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"]

# Krumhansl-Schmuckler tonal hierarchy profiles
_MAJOR_PROFILE = np.array([6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88], dtype=np.float64)
_MINOR_PROFILE = np.array([6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17], dtype=np.float64)

_MAJOR_INTERVALS = (0, 2, 4, 5, 7, 9, 11)
_MINOR_INTERVALS = (0, 2, 3, 5, 7, 8, 10)


def detect_beat_grid(wav_path: Path) -> tuple[float, list[int], list[int]]:
    """
    Returns (bpm, beat_times_ms, subdivision_grid_ms).
    Subdivides each beat into 4 steps (1/16) for bpm <= 155 or 2 steps (1/8) for bpm > 155.
    """
    import librosa

    y, sr = librosa.load(str(wav_path), sr=22050, mono=True)
    duration_ms = int(round((len(y) / float(sr)) * 1000.0))

    onset_env = librosa.onset.onset_strength(y=y, sr=sr)
    tempo, beat_frames = librosa.beat.beat_track(onset_envelope=onset_env, sr=sr, units="frames")
    bpm = float(np.atleast_1d(tempo)[0]) if np.size(tempo) > 0 else 120.0
    if not (40.0 <= bpm <= 240.0):
        bpm = 120.0
    bpm = round(bpm, 1)

    beat_times_s = librosa.frames_to_time(beat_frames, sr=sr) if len(beat_frames) > 0 else np.array([])
    beat_times_ms = [int(round(t * 1000.0)) for t in beat_times_s if t >= 0.0]

    # Fallback regular beat grid if beat tracker returns too few beats
    if len(beat_times_ms) < 4:
        step_ms = 60_000.0 / bpm
        beat_times_ms = [int(round(i * step_ms)) for i in range(int(duration_ms / step_ms) + 2)]
    else:
        diffs = np.diff(beat_times_ms)
        median_beat_ms = float(np.median(diffs)) if len(diffs) > 0 else (60_000.0 / bpm)
        median_beat_ms = max(250.0, min(1500.0, median_beat_ms))
        while beat_times_ms[0] - median_beat_ms >= 0:
            beat_times_ms.insert(0, int(round(beat_times_ms[0] - median_beat_ms)))
        while beat_times_ms[-1] + median_beat_ms <= duration_ms + median_beat_ms:
            beat_times_ms.append(int(round(beat_times_ms[-1] + median_beat_ms)))

    subdiv = 4 if bpm <= 155.0 else 2
    grid_ms: list[int] = []
    for i in range(len(beat_times_ms) - 1):
        b0 = beat_times_ms[i]
        b1 = beat_times_ms[i + 1]
        for s in range(subdiv):
            grid_ms.append(int(round(b0 + (b1 - b0) * (s / subdiv))))
    grid_ms.append(beat_times_ms[-1])
    grid_ms = sorted(set(g for g in grid_ms if g >= 0))
    return bpm, beat_times_ms, grid_ms


def quantize_notes_to_grid(
    notes: list[RawNote],
    grid_ms: list[int],
    strength: float = 0.55,
    max_shift_ms: int = 35,
) -> list[RawNote]:
    """
    Softly nudges note onsets toward the beat subdivision grid without collapsing
    plucked arpeggios into simultaneous block chords.
    """
    if not notes or not grid_ms:
        return list(notes)
    grid = np.asarray(grid_ms, dtype=np.int64)
    min_step = int(np.median(np.diff(grid))) if len(grid) > 1 else 100
    min_dur = max(60, min(140, min_step))
    strength = max(0.0, min(1.0, strength))

    out: list[RawNote] = []
    for n in notes:
        idx = int(np.searchsorted(grid, n.start_ms))
        if idx <= 0:
            nearest = int(grid[0])
        elif idx >= len(grid):
            nearest = int(grid[-1])
        else:
            left = int(grid[idx - 1])
            right = int(grid[idx])
            nearest = left if (n.start_ms - left) <= (right - n.start_ms) else right
        delta = nearest - n.start_ms
        if abs(delta) <= max_shift_ms:
            q_start = max(0, int(round(n.start_ms + delta * strength)))
        else:
            q_start = n.start_ms
        orig_dur = max(min_dur, n.end_ms - n.start_ms)
        out.append(RawNote(start_ms=q_start, end_ms=q_start + orig_dur, midi_note=n.midi_note, velocity=n.velocity))
    out.sort(key=lambda r: (r.start_ms, -r.velocity, r.midi_note))
    return out


def gate_notes_by_stem_rms(
    notes: list[RawNote],
    wav_path: Path,
    gate_ratio: float = 0.22,
) -> list[RawNote]:
    """
    Drops quiet bleed artifacts (e.g., guitar leaking into vocals.wav during intro)
    by comparing each note's local stem RMS energy against the stem's active RMS.
    """
    if not notes or not wav_path.is_file():
        return list(notes)
    import soundfile as sf

    data, sr = sf.read(str(wav_path), dtype="float32", always_2d=True)
    mono = np.mean(data, axis=1, dtype=np.float32)
    if len(mono) == 0:
        return list(notes)

    note_rms: list[float] = []
    for n in notes:
        s0 = max(0, int((n.start_ms / 1000.0) * sr))
        s1 = min(len(mono), max(s0 + 1, int((n.end_ms / 1000.0) * sr)))
        if s0 >= s1:
            note_rms.append(0.0)
        else:
            seg = mono[s0:s1]
            note_rms.append(float(np.sqrt(np.mean(seg * seg))))

    positive = sorted(r for r in note_rms if r > 1e-5)
    if not positive:
        return list(notes)
    # Use 65th percentile as reference active vocal loudness (robust to long quiet intros)
    ref_rms = positive[int(len(positive) * 0.65)]
    threshold = ref_rms * gate_ratio
    return [n for n, r in zip(notes, note_rms) if r >= threshold]


def detect_key_and_scale(wav_path: Path) -> tuple[int, str, str, set[int]]:
    """Returns (root_pc, mode ('major'|'minor'), display_name, scale_pitch_classes)."""
    import librosa

    y, sr = librosa.load(str(wav_path), sr=22050, mono=True, duration=120.0)
    chroma = librosa.feature.chroma_cqt(y=y, sr=sr)
    chroma_vec = np.mean(chroma, axis=1)
    if np.std(chroma_vec) < 1e-8:
        return 0, "major", "C major", {0, 2, 4, 5, 7, 9, 11}

    best_score = -999.0
    best_root = 0
    best_mode = "major"
    for root in range(12):
        maj_rot = np.roll(_MAJOR_PROFILE, root)
        min_rot = np.roll(_MINOR_PROFILE, root)
        maj_corr = float(np.corrcoef(chroma_vec, maj_rot)[0, 1])
        min_corr = float(np.corrcoef(chroma_vec, min_rot)[0, 1])
        if maj_corr > best_score:
            best_score = maj_corr
            best_root = root
            best_mode = "major"
        if min_corr > best_score:
            best_score = min_corr
            best_root = root
            best_mode = "minor"

    intervals = _MAJOR_INTERVALS if best_mode == "major" else _MINOR_INTERVALS
    scale_pcs = {(best_root + iv) % 12 for iv in intervals}
    key_name = f"{NOTE_NAMES[best_root]} {best_mode}"
    return best_root, best_mode, key_name, scale_pcs


def filter_by_scale(notes: list[RawNote], scale_pcs: set[int]) -> list[RawNote]:
    if not notes or not scale_pcs:
        return list(notes)
    kept: list[RawNote] = []
    for n in notes:
        if (n.midi_note % 12) in scale_pcs:
            kept.append(n)
        else:
            dur = n.end_ms - n.start_ms
            # Drop weak/short out-of-scale artifacts; keep strong intentional chromatic notes
            if n.velocity >= 68 and dur >= 110:
                kept.append(n)
    return kept


def _remove_octave_ghosts(notes: list[RawNote], window_ms: int = 60, allow_lower_ghost: bool = True) -> list[RawNote]:
    if not notes:
        return []
    ordered = sorted(notes, key=lambda n: (n.start_ms, -n.velocity))
    drop = [False] * len(ordered)
    for i, a in enumerate(ordered):
        if drop[i]:
            continue
        for j in range(i + 1, len(ordered)):
            b = ordered[j]
            if b.start_ms - a.start_ms > window_ms:
                break
            if drop[j]:
                continue
            diff = b.midi_note - a.midi_note
            if diff == 12 and b.velocity < a.velocity * 0.92:
                drop[j] = True
            elif allow_lower_ghost and diff == -12 and b.velocity < a.velocity * 0.78:
                drop[j] = True
            elif diff == -12 and a.velocity < b.velocity * 0.92:
                drop[i] = True
                break
            elif allow_lower_ghost and diff == 12 and a.velocity < b.velocity * 0.78:
                drop[i] = True
                break
    return [n for idx, n in enumerate(ordered) if not drop[idx]]


def clean_monophonic_part(notes: list[RawNote], min_note_ms: int = 80, max_gap_merge_ms: int = 65) -> list[RawNote]:
    """Produces a crisp single-line melody/bass part without octave glitches or vibrato stutter."""
    filtered = [n for n in notes if (n.end_ms - n.start_ms) >= min_note_ms]
    if not filtered:
        return []

    filtered = _remove_octave_ghosts(filtered, window_ms=60, allow_lower_ghost=True)
    filtered.sort(key=lambda n: (n.start_ms, -n.velocity))

    # Resolve overlaps cleanly into a single melodic line
    mono: list[RawNote] = []
    for n in filtered:
        if not mono:
            mono.append(n)
            continue
        prev = mono[-1]
        if n.start_ms < prev.start_ms + 35:
            # Simultaneous attack: keep stronger note
            if n.velocity > prev.velocity:
                mono[-1] = n
            continue
        if n.start_ms < prev.end_ms:
            if prev.end_ms - n.start_ms > 200 and n.velocity < prev.velocity * 0.72:
                # Weak blip swallowed by a strong sustained note
                continue
            trimmed_end = max(prev.start_ms + 45, n.start_ms)
            mono[-1] = RawNote(prev.start_ms, trimmed_end, prev.midi_note, prev.velocity)
        mono.append(n)

    # Remove isolated single-note octave glitches (>=14 semitone jump from both close neighbors)
    if len(mono) >= 3:
        cleaned: list[RawNote] = [mono[0]]
        for i in range(1, len(mono) - 1):
            p = cleaned[-1]
            c = mono[i]
            nx = mono[i + 1]
            near = (c.start_ms - p.start_ms <= 450) and (nx.start_ms - c.start_ms <= 450)
            if near and abs(c.midi_note - p.midi_note) >= 14 and abs(c.midi_note - nx.midi_note) >= 14:
                continue
            cleaned.append(c)
        cleaned.append(mono[-1])
        mono = cleaned

    # Merge same-pitch vibrato stutters
    merged: list[RawNote] = []
    for n in mono:
        if merged and merged[-1].midi_note == n.midi_note and (n.start_ms - merged[-1].end_ms) <= max_gap_merge_ms:
            prev = merged[-1]
            merged[-1] = RawNote(prev.start_ms, max(prev.end_ms, n.end_ms), prev.midi_note, max(prev.velocity, n.velocity))
        else:
            merged.append(n)
    return merged


def clean_harmony_part(notes: list[RawNote], min_note_ms: int = 85, max_poly: int = 3) -> list[RawNote]:
    """Cleans polyphonic guitar/piano stems by removing bleed, octave ghosts, and dense clutter."""
    filtered = [n for n in notes if (n.end_ms - n.start_ms) >= min_note_ms and n.velocity >= 34]
    if not filtered:
        return []

    filtered = _remove_octave_ghosts(filtered, window_ms=65, allow_lower_ghost=False)
    filtered.sort(key=lambda n: (n.start_ms, -n.velocity, -n.midi_note))

    out: list[RawNote] = []
    last_start_by_pitch: dict[int, int] = {}
    i = 0
    total = len(filtered)
    while i < total:
        g_start = filtered[i].start_ms
        group: list[RawNote] = []
        while i < total and filtered[i].start_ms - g_start <= 35:
            group.append(filtered[i])
            i += 1
        group.sort(key=lambda n: (-n.velocity, -n.midi_note))
        added = 0
        for n in group:
            if added >= max_poly:
                break
            prev_t = last_start_by_pitch.get(n.midi_note)
            if prev_t is not None and g_start - prev_t < 60:
                continue
            out.append(n)
            last_start_by_pitch[n.midi_note] = g_start
            added += 1
    return out


def _nearest_in_range(midi_note: int, low: int, high: int) -> int:
    n = midi_note
    while n < low:
        n += 12
    while n > high:
        n -= 12
    return n


def arrange_from_detected_chords(
    other_wav: Path,
    bass_wav: Path,
    beat_times_ms: list[int],
    root_pc: int,
    mode: str,
    scale_pcs: set[int],
) -> tuple[list[RawNote], list[RawNote], list[RawNote]]:
    """
    Detects chords directly from the separated audio (other + bass stems) on every half-bar
    and generates clean, studio-tight bass, guitar, and piano accompaniment locked to beat_times_ms.
    """
    import librosa

    if len(beat_times_ms) < 4:
        return [], [], []

    sr = 22050
    y_other, _ = librosa.load(str(other_wav), sr=sr, mono=True)
    y_bass, _ = librosa.load(str(bass_wav), sr=sr, mono=True)
    min_len = min(len(y_other), len(y_bass))
    y_mix = y_other[:min_len] + 0.85 * y_bass[:min_len]

    hop_length = 512
    chroma = librosa.feature.chroma_cqt(y=y_mix, sr=sr, hop_length=hop_length)
    rms = librosa.feature.rms(y=y_mix, hop_length=hop_length)[0]
    positive_rms = rms[rms > 1e-4]
    if len(positive_rms) == 0:
        return [], [], []
    rms_gate = float(np.median(positive_rms)) * 0.14

    # Build 24 major/minor triad templates
    templates: list[tuple[int, str, np.ndarray]] = []
    for r in range(12):
        maj = np.zeros(12, dtype=np.float64)
        maj[r] = 1.0
        maj[(r + 4) % 12] = 0.82
        maj[(r + 7) % 12] = 0.90
        maj /= np.linalg.norm(maj)
        templates.append((r, "maj", maj))

        mnr = np.zeros(12, dtype=np.float64)
        mnr[r] = 1.0
        mnr[(r + 3) % 12] = 0.82
        mnr[(r + 7) % 12] = 0.90
        mnr /= np.linalg.norm(mnr)
        templates.append((r, "min", mnr))

    def detect_chord_for_span(t0_ms: int, t1_ms: int, prev_idx: int) -> tuple[int, int, str] | None:
        f0 = max(0, int((t0_ms / 1000.0) * sr / hop_length))
        f1 = min(chroma.shape[1], max(f0 + 1, int((t1_ms / 1000.0) * sr / hop_length)))
        if f0 >= f1 or f0 >= len(rms):
            return None
        seg_rms = float(np.mean(rms[f0:min(f1, len(rms))]))
        if seg_rms < rms_gate:
            return None
        vec = np.mean(chroma[:, f0:f1], axis=1)
        norm = float(np.linalg.norm(vec))
        if norm < 1e-6:
            return None
        vec = vec / norm

        best_idx = 0
        best_score = -999.0
        for idx, (r, qual, tmpl) in enumerate(templates):
            score = float(np.dot(vec, tmpl))
            # Diatonic bonus keeps progressions coherent and reduces false chromatics
            third = (r + (4 if qual == "maj" else 3)) % 12
            fifth = (r + 7) % 12
            if r in scale_pcs and third in scale_pcs and fifth in scale_pcs:
                score += 0.08
            elif r in scale_pcs:
                score += 0.03
            # Light stickiness prevents rapid flicker between similar chords
            if idx == prev_idx:
                score += 0.04
            if score > best_score:
                best_score = score
                best_idx = idx
        r, qual, _ = templates[best_idx]
        return best_idx, r, qual

    bass_notes: list[RawNote] = []
    guitar_notes: list[RawNote] = []
    piano_notes: list[RawNote] = []

    prev_chord_idx = -1
    # Step in 2-beat (half-bar) windows
    for bi in range(0, len(beat_times_ms) - 1, 2):
        t0 = beat_times_ms[bi]
        t_mid = beat_times_ms[bi + 1] if bi + 1 < len(beat_times_ms) else t0 + 500
        t1 = beat_times_ms[bi + 2] if bi + 2 < len(beat_times_ms) else t_mid + (t_mid - t0)
        beat_dur = max(200, t_mid - t0)

        detected = detect_chord_for_span(t0, t1, prev_chord_idx)
        if detected is None:
            prev_chord_idx = -1
            continue
        prev_chord_idx, c_root, c_qual = detected
        third_iv = 4 if c_qual == "maj" else 3
        fifth_iv = 7

        # Bass: crisp root on beat 1, fifth on beat 2 (in F#1..F#3 = 30..54)
        b_root = _nearest_in_range(36 + c_root, 30, 54)
        b_fifth = _nearest_in_range(b_root + fifth_iv, 30, 54)
        bass_notes.append(RawNote(t0, t0 + int(beat_dur * 0.85), b_root, 108))
        bass_notes.append(RawNote(t_mid, t_mid + int(beat_dur * 0.80), b_fifth, 90))

        # Guitar: clean strummed triad on beat 1 + upbeat arpeggio on half-beats (F#2..F#4 = 42..66)
        g_root = _nearest_in_range(48 + c_root, 42, 66)
        g_third = _nearest_in_range(g_root + third_iv, 42, 66)
        g_fifth = _nearest_in_range(g_root + fifth_iv, 42, 66)
        strum_dur = int(beat_dur * 0.72)
        guitar_notes.append(RawNote(t0, t0 + strum_dur, g_root, 96))
        guitar_notes.append(RawNote(t0, t0 + strum_dur, g_third, 88))
        guitar_notes.append(RawNote(t0, t0 + strum_dur, g_fifth, 92))
        guitar_notes.append(RawNote(t0 + beat_dur // 2, t0 + beat_dur, g_fifth, 76))
        guitar_notes.append(RawNote(t_mid, t_mid + int(beat_dur * 0.65), g_third, 86))
        guitar_notes.append(RawNote(t_mid, t_mid + int(beat_dur * 0.65), g_fifth, 84))
        guitar_notes.append(RawNote(t_mid + beat_dur // 2, t1, g_root, 74))

        # Piano: clean triad voicing on beat 1 (F#3..F#5 = 54..78)
        p_root = _nearest_in_range(60 + c_root, 54, 78)
        p_third = _nearest_in_range(p_root + third_iv, 54, 78)
        p_fifth = _nearest_in_range(p_root + fifth_iv, 54, 78)
        p_dur = max(180, int((t1 - t0) * 0.85))
        piano_notes.append(RawNote(t0, t0 + p_dur, p_root, 96))
        piano_notes.append(RawNote(t0, t0 + p_dur, p_third, 88))
        piano_notes.append(RawNote(t0, t0 + p_dur, p_fifth, 90))

    return bass_notes, guitar_notes, piano_notes
