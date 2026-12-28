from __future__ import annotations

import hashlib
import os
import shutil
import subprocess
import sys
from pathlib import Path

import numpy as np

from instruments import (
    INSTRUMENT_PROFILES,
    RawNote,
    clean_and_convert_notes,
    compute_duration_ms,
    find_best_global_transpose,
)
from audio_musical import (
    arrange_from_detected_chords,
    clean_harmony_part,
    clean_monophonic_part,
    detect_beat_grid,
    detect_key_and_scale,
    filter_by_scale,
    gate_notes_by_stem_rms,
    quantize_notes_to_grid,
)

CACHE_DIR = Path(__file__).resolve().parent / ".cache"


def _file_sha256_short(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()[:16]


def _decode_to_wav(audio_path: Path, out_wav: Path) -> Path:
    if out_wav.is_file() and out_wav.stat().st_size > 1000:
        return out_wav
    out_wav.parent.mkdir(parents=True, exist_ok=True)
    cmd = [
        "ffmpeg", "-y", "-v", "error",
        "-i", str(audio_path),
        "-ac", "2", "-ar", "44100",
        str(out_wav),
    ]
    res = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace")
    if res.returncode != 0:
        raise RuntimeError(f"ffmpeg failed decoding {audio_path}: {res.stdout}")
    return out_wav


def _detect_torch_device() -> str:
    try:
        import torch
        if not torch.cuda.is_available():
            return "cpu"
        # Smoke test actual CUDA kernel execution (guards against RTX 5080 sm_120 mismatch)
        x = torch.zeros((1, 2, 16), device="cuda")
        y = torch.nn.functional.relu(x + 1.0)
        _ = float(y.sum().item())
        return "cuda"
    except Exception as exc:
        print(f"CUDA unavailable or incompatible ({exc}); falling back to CPU for Demucs.")
        return "cpu"


def separate_stems(audio_path: Path, model_name: str = "htdemucs") -> dict[str, Path]:
    key = _file_sha256_short(audio_path)
    song_cache = CACHE_DIR / key
    stems_dir = song_cache / "stems" / model_name / "input"
    expected = {s: stems_dir / f"{s}.wav" for s in ("vocals", "bass", "other", "drums")}
    if all(p.is_file() and p.stat().st_size > 1000 for p in expected.values()):
        print(f"Using cached Demucs stems: {stems_dir}")
        return expected

    wav_path = _decode_to_wav(audio_path, song_cache / "input.wav")
    device = _detect_torch_device()
    print(f"Separating stems with Demucs ({model_name}) on {device}...")

    out_root = song_cache / "stems"
    out_root.mkdir(parents=True, exist_ok=True)
    cmd = [
        sys.executable, "-m", "demucs",
        "-n", model_name,
        "-d", device,
        "-o", str(out_root),
        str(wav_path),
    ]
    res = subprocess.run(cmd, env={**os.environ, "PYTHONIOENCODING": "utf-8"})
    if res.returncode != 0 and device == "cuda":
        print("Demucs failed on CUDA, retrying on CPU...")
        cmd[cmd.index("cuda")] = "cpu"
        res = subprocess.run(cmd, env={**os.environ, "PYTHONIOENCODING": "utf-8"})
    if res.returncode != 0:
        raise RuntimeError(f"Demucs failed with exit code {res.returncode}")

    if not all(p.is_file() for p in expected.values()):
        raise RuntimeError(f"Expected stems missing under {stems_dir}")
    return expected


def _estimate_bpm(wav_path: Path) -> float:
    try:
        import librosa
        y, sr = librosa.load(str(wav_path), sr=22050, mono=True, duration=90.0)
        tempo, _ = librosa.beat.beat_track(y=y, sr=sr)
        val = float(np.atleast_1d(tempo)[0])
        if 40.0 <= val <= 240.0:
            return round(val, 1)
    except Exception as exc:
        print(f"BPM estimation skipped ({exc})")
    return 120.0


def _transcribe_stem_onnx(
    wav_path: Path,
    onset_threshold: float = 0.5,
    frame_threshold: float = 0.3,
    min_note_length_ms: float = 70.0,
    min_freq_hz: float | None = None,
    max_freq_hz: float | None = None,
    min_amplitude: float = 0.15,
) -> list[RawNote]:
    from basic_pitch import ICASSP_2022_MODEL_PATH
    from basic_pitch.inference import Model, predict

    model_path = Path(str(ICASSP_2022_MODEL_PATH))
    if model_path.is_dir():
        onnx_candidate = model_path.with_suffix(".onnx")
        if onnx_candidate.is_file():
            model_path = onnx_candidate
    elif not model_path.suffix == ".onnx":
        onnx_candidate = model_path.with_suffix(".onnx")
        if onnx_candidate.is_file():
            model_path = onnx_candidate

    model = Model(str(model_path))
    _, _, note_events = predict(
        audio_path=str(wav_path),
        model_or_model_path=model,
        onset_threshold=onset_threshold,
        frame_threshold=frame_threshold,
        minimum_note_length=min_note_length_ms,
        minimum_frequency=min_freq_hz,
        maximum_frequency=max_freq_hz,
        multiple_pitch_bends=False,
        melodia_trick=True,
    )

    notes: list[RawNote] = []
    for ev in note_events:
        start_s, end_s, pitch, amplitude = float(ev[0]), float(ev[1]), int(ev[2]), float(ev[3])
        if amplitude < min_amplitude:
            continue
        start_ms = max(0, int(round(start_s * 1000.0)))
        end_ms = max(start_ms + 45, int(round(end_s * 1000.0)))
        vel = max(1, min(127, int(round(amplitude * 127.0))))
        notes.append(RawNote(start_ms=start_ms, end_ms=end_ms, midi_note=pitch, velocity=vel))
    return notes


def convert_audio_to_song(
    audio_path: Path,
    title: str | None = None,
    transpose: int = 0,
    auto_key: bool = False,
    max_poly: int | None = None,
    min_note_ms: int = 60,
    audio_mode: str = "clean",
) -> dict:
    mode = audio_mode.lower().strip()
    if mode not in ("raw", "clean", "chords"):
        raise ValueError(f"Unknown audio_mode '{audio_mode}'. Expected: clean, chords, raw")

    stems = separate_stems(audio_path)
    input_wav = CACHE_DIR / _file_sha256_short(audio_path) / "input.wav"
    print(f"Audio mode: {mode}")

    if mode == "raw":
        bpm = _estimate_bpm(input_wav)
        print(f"Estimated BPM: {bpm}")
        key_name = None
        beat_times_ms: list[int] = []
        grid_ms: list[int] = []
        root_pc, key_mode, scale_pcs = 0, "major", set()
    else:
        bpm, beat_times_ms, grid_ms = detect_beat_grid(input_wav)
        root_pc, key_mode, key_name, scale_pcs = detect_key_and_scale(input_wav)
        print(f"Estimated BPM: {bpm} | Key: {key_name} | Beats: {len(beat_times_ms)} | Grid: {len(grid_ms)}")

    bass_raw: list[RawNote] = []
    other_raw: list[RawNote] = []
    vocals_raw: list[RawNote] = []

    if mode in ("raw", "clean"):
        print("Transcribing bass stem...")
        bass_raw = _transcribe_stem_onnx(
            stems["bass"],
            onset_threshold=0.52,
            frame_threshold=0.35,
            min_note_length_ms=90.0,
            min_freq_hz=35.0,
            max_freq_hz=350.0,
            min_amplitude=0.22,
        )
        print(f"  bass raw notes: {len(bass_raw)}")

        print("Transcribing other (guitar/keys) stem...")
        other_raw = _transcribe_stem_onnx(
            stems["other"],
            onset_threshold=0.50,
            frame_threshold=0.32,
            min_note_length_ms=70.0,
            min_freq_hz=80.0,
            max_freq_hz=1800.0,
            min_amplitude=0.20,
        )
        print(f"  other raw notes: {len(other_raw)}")

    print("Transcribing vocals (melody/flute) stem...")
    vocals_raw = _transcribe_stem_onnx(
        stems["vocals"],
        onset_threshold=0.52,
        frame_threshold=0.34,
        min_note_length_ms=80.0,
        min_freq_hz=120.0,
        max_freq_hz=1400.0,
        min_amplitude=0.24,
    )
    print(f"  vocals raw notes: {len(vocals_raw)}")

    chord_bass: list[RawNote] = []
    chord_guitar: list[RawNote] = []
    chord_piano: list[RawNote] = []
    if mode == "chords":
        print("Detecting chords and generating clean accompaniment...")
        chord_bass, chord_guitar, chord_piano = arrange_from_detected_chords(
            stems["other"], stems["bass"], beat_times_ms, root_pc, key_mode, scale_pcs
        )
        print(f"  chord notes: bass={len(chord_bass)}, guitar={len(chord_guitar)}, piano={len(chord_piano)}")

    if mode == "raw":
        all_for_key = bass_raw + other_raw + vocals_raw
        if not all_for_key:
            raise RuntimeError(f"No notes extracted from audio: {audio_path}")
        if auto_key:
            auto_shift = find_best_global_transpose((n.midi_note for n in all_for_key), base_midi=42)
            transpose += auto_shift
            print(f"Auto-key shift: {auto_shift:+d} semitones (total transpose: {transpose:+d})")

        parts: list[dict] = []
        if other_raw:
            g_prof = INSTRUMENT_PROFILES["guitar"]
            guitar_notes = clean_and_convert_notes(
                other_raw, base_midi=g_prof.base_midi, transpose=transpose,
                max_poly=max_poly if max_poly is not None else 4, min_note_ms=min_note_ms, merge_window_ms=30,
            )
            if guitar_notes:
                parts.append({"id": "guitar", "name": g_prof.name, "instrument": "guitar", "baseMidi": g_prof.base_midi, "notes": guitar_notes})
        if bass_raw:
            b_prof = INSTRUMENT_PROFILES["bass"]
            bass_notes = clean_and_convert_notes(
                bass_raw, base_midi=b_prof.base_midi, transpose=transpose,
                max_poly=1, min_note_ms=max(min_note_ms, 80), merge_window_ms=40,
            )
            if bass_notes:
                parts.append({"id": "bass", "name": b_prof.name, "instrument": "bass", "baseMidi": b_prof.base_midi, "notes": bass_notes})
        if vocals_raw:
            f_prof = INSTRUMENT_PROFILES["flute"]
            flute_notes = clean_and_convert_notes(
                vocals_raw, base_midi=f_prof.base_midi, transpose=transpose,
                max_poly=1, min_note_ms=max(min_note_ms, 70), merge_window_ms=35,
            )
            if flute_notes:
                parts.append({"id": "flute", "name": f_prof.name, "instrument": "flute", "baseMidi": f_prof.base_midi, "notes": flute_notes})
        if other_raw:
            p_prof = INSTRUMENT_PROFILES["piano"]
            piano_notes = clean_and_convert_notes(
                other_raw, base_midi=p_prof.base_midi, transpose=transpose,
                max_poly=max_poly if max_poly is not None else 4, min_note_ms=min_note_ms, merge_window_ms=30,
            )
            if piano_notes:
                parts.append({"id": "piano", "name": p_prof.name, "instrument": "piano", "baseMidi": p_prof.base_midi, "notes": piano_notes})
        solo_raw = (vocals_raw + other_raw) if (vocals_raw or other_raw) else bass_raw
        solo_notes = clean_and_convert_notes(
            solo_raw, base_midi=INSTRUMENT_PROFILES["guitar"].base_midi, transpose=transpose,
            max_poly=max_poly if max_poly is not None else 4, min_note_ms=min_note_ms, merge_window_ms=30,
        )
        if solo_notes:
            parts.append({"id": "solo", "name": "Соло (все)", "instrument": "guitar", "baseMidi": INSTRUMENT_PROFILES["guitar"].base_midi, "notes": solo_notes})
    else:
        # Clean & Chords modes: RMS-gate vocal bleed, preserve chromatic/borrowed chords
        # (like D# in B and Cm inside G major in Radiohead - Creep), and softly quantize.
        gated_vocals = gate_notes_by_stem_rms(vocals_raw, stems["vocals"], gate_ratio=0.24)
        print(f"  vocal RMS gate: {len(vocals_raw)} -> {len(gated_vocals)} notes")
        clean_vocals = quantize_notes_to_grid(
            clean_monophonic_part(gated_vocals, min_note_ms=max(min_note_ms, 75)),
            grid_ms,
            strength=0.55,
            max_shift_ms=35,
        )
        if mode == "clean":
            clean_bass = quantize_notes_to_grid(
                clean_monophonic_part(bass_raw, min_note_ms=max(min_note_ms, 80)),
                grid_ms,
                strength=0.55,
                max_shift_ms=35,
            )
            clean_other = quantize_notes_to_grid(
                clean_harmony_part(other_raw, min_note_ms=max(min_note_ms, 70), max_poly=max_poly or 4),
                grid_ms,
                strength=0.55,
                max_shift_ms=35,
            )
            guitar_src = clean_other
            piano_src = clean_other
            bass_src = clean_bass
        else:
            bass_src = chord_bass
            guitar_src = chord_guitar
            piano_src = chord_piano

        all_for_key = bass_src + guitar_src + clean_vocals
        if not all_for_key:
            raise RuntimeError(f"No notes extracted from audio: {audio_path}")
        if auto_key:
            auto_shift = find_best_global_transpose((n.midi_note for n in all_for_key), base_midi=42)
            transpose += auto_shift
            print(f"Auto-key shift: {auto_shift:+d} semitones (total transpose: {transpose:+d})")

        parts = []
        if guitar_src:
            g_prof = INSTRUMENT_PROFILES["guitar"]
            guitar_notes = clean_and_convert_notes(
                guitar_src, base_midi=g_prof.base_midi, transpose=transpose,
                max_poly=max_poly if max_poly is not None else 4, min_note_ms=min_note_ms, merge_window_ms=18,
            )
            if guitar_notes:
                parts.append({"id": "guitar", "name": g_prof.name, "instrument": "guitar", "baseMidi": g_prof.base_midi, "notes": guitar_notes})
        if bass_src:
            b_prof = INSTRUMENT_PROFILES["bass"]
            bass_notes = clean_and_convert_notes(
                bass_src, base_midi=b_prof.base_midi, transpose=transpose,
                max_poly=1, min_note_ms=max(min_note_ms, 70), merge_window_ms=25,
            )
            if bass_notes:
                parts.append({"id": "bass", "name": b_prof.name, "instrument": "bass", "baseMidi": b_prof.base_midi, "notes": bass_notes})
        if clean_vocals:
            f_prof = INSTRUMENT_PROFILES["flute"]
            flute_notes = clean_and_convert_notes(
                clean_vocals, base_midi=f_prof.base_midi, transpose=transpose,
                max_poly=1, min_note_ms=max(min_note_ms, 70), merge_window_ms=20,
            )
            if flute_notes:
                parts.append({"id": "flute", "name": f_prof.name, "instrument": "flute", "baseMidi": f_prof.base_midi, "notes": flute_notes})
        if piano_src:
            p_prof = INSTRUMENT_PROFILES["piano"]
            piano_notes = clean_and_convert_notes(
                piano_src, base_midi=p_prof.base_midi, transpose=transpose,
                max_poly=max_poly if max_poly is not None else 4, min_note_ms=min_note_ms, merge_window_ms=18,
            )
            if piano_notes:
                parts.append({"id": "piano", "name": p_prof.name, "instrument": "piano", "baseMidi": p_prof.base_midi, "notes": piano_notes})

        # Solo prioritizes vocal melody over softer accompaniment
        boosted_vocals = [RawNote(n.start_ms, n.end_ms, n.midi_note, min(127, n.velocity + 30)) for n in clean_vocals]
        softer_support = [RawNote(n.start_ms, n.end_ms, n.midi_note, max(20, int(n.velocity * 0.72))) for n in guitar_src]
        solo_raw = boosted_vocals + softer_support if (boosted_vocals or softer_support) else bass_src
        solo_notes = clean_and_convert_notes(
            solo_raw, base_midi=INSTRUMENT_PROFILES["guitar"].base_midi, transpose=transpose,
            max_poly=max_poly if max_poly is not None else 4, min_note_ms=min_note_ms, merge_window_ms=18,
        )
        if solo_notes:
            parts.append({"id": "solo", "name": "Соло (все)", "instrument": "guitar", "baseMidi": INSTRUMENT_PROFILES["guitar"].base_midi, "notes": solo_notes})

    song_title = title.strip() if title and title.strip() else audio_path.stem
    source_tag = "audio" if mode == "raw" else f"audio-{mode}"
    return {
        "version": 1,
        "title": song_title,
        "source": source_tag,
        "bpm": bpm,
        "durationMs": compute_duration_ms(parts),
        "parts": parts,
    }
