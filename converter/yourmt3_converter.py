from __future__ import annotations

import argparse
from collections import Counter
import hashlib
import os
import shutil
import subprocess
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from audio_musical import (
    clean_harmony_part,
    clean_monophonic_part,
    detect_beat_grid,
    detect_key_and_scale,
    filter_by_scale,
    quantize_notes_to_grid,
)
from convert_song import DEFAULT_OUT_DIR, resolve_mc_songs_dir
from instruments import (
    INSTRUMENT_PROFILES,
    RawNote,
    clean_and_convert_notes,
    compute_duration_ms,
    find_best_global_transpose,
    slugify_filename,
    write_song_json,
)
from midi_converter import classify_track, parse_midi_tracks

ROOT_DIR = Path(__file__).resolve().parent.parent
YOURMT3_DIR = ROOT_DIR / "yourmt3"
CACHE_DIR = Path(__file__).resolve().parent / ".cache" / "yourmt3"
AUDIO_EXTS = {".mp3", ".wav", ".ogg", ".flac", ".m4a"}

MODEL_SPECS = {
    "moe_nops": {
        "ckpt": "mc13_256_g4_all_v7_mt3f_sqr_rms_moe_wf4_n8k2_silu_rope_rp_b36_nops@last.ckpt",
        "rel_ckpt": "amt/logs/2024/mc13_256_g4_all_v7_mt3f_sqr_rms_moe_wf4_n8k2_silu_rope_rp_b36_nops/checkpoints/last.ckpt",
        "args": [
            "-p", "2024", "-tk", "mc13_full_plus_256", "-dec", "multi-t5",
            "-nl", "26", "-enc", "perceiver-tf", "-sqr", "1", "-ff", "moe",
            "-wf", "4", "-nmoe", "8", "-kmoe", "2", "-act", "silu", "-epe", "rope",
            "-rp", "1", "-ac", "spec", "-hop", "300", "-atc", "1",
        ],
    },
    "moe_ps": {
        "ckpt": "mc13_256_g4_all_v7_mt3f_sqr_rms_moe_wf4_n8k2_silu_rope_rp_b80_ps2@model.ckpt",
        "rel_ckpt": "amt/logs/2024/mc13_256_g4_all_v7_mt3f_sqr_rms_moe_wf4_n8k2_silu_rope_rp_b80_ps2/checkpoints/model.ckpt",
        "args": [
            "-p", "2024", "-tk", "mc13_full_plus_256", "-dec", "multi-t5",
            "-nl", "26", "-enc", "perceiver-tf", "-sqr", "1", "-ff", "moe",
            "-wf", "4", "-nmoe", "8", "-kmoe", "2", "-act", "silu", "-epe", "rope",
            "-rp", "1", "-ac", "spec", "-hop", "300", "-atc", "1",
        ],
    },
}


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


def _detect_device(requested: str) -> str:
    if requested == "cpu":
        return "cpu"
    try:
        import torch
        if torch.cuda.is_available():
            x = torch.randn((4, 4), device="cuda")
            y = x @ x
            _ = float(y.sum().item())
            return "cuda"
        if requested == "cuda":
            raise RuntimeError("CUDA requested but torch.cuda.is_available() is False")
    except Exception as exc:
        if requested == "cuda":
            raise
        print(f"[!] CUDA unavailable ({exc}); falling back to CPU.")
    return "cpu"


def _ensure_checkpoint(model_key: str) -> None:
    spec = MODEL_SPECS[model_key]
    ckpt_file = YOURMT3_DIR / spec["rel_ckpt"]
    if ckpt_file.is_file():
        return
    print(f"Downloading YourMT3+ checkpoint ({model_key}) from HuggingFace...")
    from huggingface_hub import snapshot_download
    snapshot_download(
        repo_id="mimbres/YourMT3",
        repo_type="space",
        local_dir=str(YOURMT3_DIR),
        allow_patterns=["model_helper.py", "amt/src/**", spec["rel_ckpt"]],
    )


def _load_yourmt3(model_key: str, device: str):
    import torch

    _ensure_checkpoint(model_key)
    src_dir = str(YOURMT3_DIR / "amt" / "src")
    root_str = str(YOURMT3_DIR)
    if src_dir not in sys.path:
        sys.path.insert(0, src_dir)
    if root_str not in sys.path:
        sys.path.insert(0, root_str)

    spec = MODEL_SPECS[model_key]
    precision = "bf16-mixed" if device == "cuda" else "32"
    cli_args = [spec["ckpt"], *spec["args"], "-pr", precision]

    prev_cwd = os.getcwd()
    try:
        os.chdir(YOURMT3_DIR)
        from model_helper import load_model_checkpoint
        model = load_model_checkpoint(args=cli_args, device="cpu")
    finally:
        os.chdir(prev_cwd)

    model = model.to(device).eval()
    return model


def _run_yourmt3_to_midi(
    model,
    wav_path: Path,
    cached_midi: Path,
    device: str,
    batch_size: int = 8,
) -> Path:
    import numpy as np
    import soundfile as sf
    import torch
    import torchaudio

    src_dir = str(YOURMT3_DIR / "amt" / "src")
    if src_dir not in sys.path:
        sys.path.insert(0, src_dir)

    from utils.audio import slice_padded_array
    from utils.event2note import merge_zipped_note_events_and_ties_to_notes
    from utils.note2event import mix_notes
    from utils.utils import write_model_output_as_midi

    t0 = time.perf_counter()
    data, sr = sf.read(str(wav_path), dtype="float32", always_2d=True)
    mono = np.mean(data, axis=1, dtype=np.float32)
    audio = torch.from_numpy(mono).unsqueeze(0)
    target_sr = int(model.audio_cfg["sample_rate"])
    if sr != target_sr:
        audio = torchaudio.functional.resample(audio, sr, target_sr)

    input_frames = int(model.audio_cfg["input_frames"])
    audio_segments = slice_padded_array(audio.numpy(), input_frames, input_frames)
    seg_tensor = torch.from_numpy(audio_segments.astype("float32")).to(device).unsqueeze(1)
    n_seg = int(seg_tensor.shape[0])
    print(f"YourMT3+ inference on {device} ({n_seg} segments, bsz={batch_size})...")

    t_inf = time.perf_counter()
    with torch.inference_mode():
        if device == "cuda":
            with torch.autocast(device_type="cuda", dtype=torch.bfloat16):
                pred_token_arr, _ = model.inference_file(bsz=batch_size, audio_segments=seg_tensor)
        else:
            pred_token_arr, _ = model.inference_file(bsz=batch_size, audio_segments=seg_tensor)
    inf_sec = time.perf_counter() - t_inf

    num_channels = model.task_manager.num_decoding_channels
    start_secs_file = [input_frames * i / target_sr for i in range(n_seg)]
    pred_notes_in_file = []
    n_err_cnt = Counter()
    for ch in range(num_channels):
        pred_token_arr_ch = [arr[:, ch, :] for arr in pred_token_arr]
        zipped_note_events_and_tie, _list_events, _ne_err_cnt = model.task_manager.detokenize_list_batches(
            pred_token_arr_ch, start_secs_file, return_events=True
        )
        pred_notes_ch, n_err_cnt_ch = merge_zipped_note_events_and_ties_to_notes(zipped_note_events_and_tie)
        pred_notes_in_file.append(pred_notes_ch)
        n_err_cnt += n_err_cnt_ch
    pred_notes = mix_notes(pred_notes_in_file)

    tmp_root = CACHE_DIR / "_tmp_out"
    tmp_root.mkdir(parents=True, exist_ok=True)
    track_name = cached_midi.stem
    write_model_output_as_midi(pred_notes, str(tmp_root), track_name, model.midi_output_inverse_vocab)
    generated = tmp_root / "model_output" / f"{track_name}.mid"
    if not generated.is_file():
        raise RuntimeError(f"Expected YourMT3+ MIDI missing: {generated}")
    cached_midi.parent.mkdir(parents=True, exist_ok=True)
    shutil.move(str(generated), str(cached_midi))
    total_sec = time.perf_counter() - t0
    print(f"YourMT3+ done: inference={inf_sec:.2f}s, total={total_sec:.2f}s -> {cached_midi.name}")
    return cached_midi


def _convert_midi_tracks_to_song(
    midi_path: Path,
    wav_path: Path,
    title: str,
    transpose: int,
    auto_key: bool,
    raw_midi: bool,
    max_poly: int | None,
    min_note_ms: int,
) -> dict:
    tracks, _midi_bpm = parse_midi_tracks(midi_path)
    if not tracks:
        raise RuntimeError(f"No playable non-drum notes found in YourMT3+ MIDI: {midi_path}")

    print(f"YourMT3+ multi-track MIDI: {len(tracks)} playable track(s)")
    grouped: dict[str, list[RawNote]] = {k: [] for k in INSTRUMENT_PROFILES}
    all_raw: list[RawNote] = []
    for t in tracks:
        bucket = classify_track(t)
        print(
            f"  [{t.index}] name={t.name!r} prog={t.program} notes={len(t.notes)} "
            f"pitch={t.min_pitch}..{t.max_pitch} (avg {t.avg_pitch:.1f}) -> {bucket}"
        )
        grouped[bucket].extend(t.notes)
        all_raw.extend(t.notes)

    # YourMT3+ often splits a single guitar across Guitar/Strings/Organ/Piano in different sections
    # (e.g., distorted chorus jumps into Organ). Merge all harmonic backing tracks into a unified pool
    # so neither guitar nor piano ever goes silent mid-song.
    grouped_harmony: list[RawNote] = []
    vocal_notes: list[RawNote] = []
    for t in tracks:
        t_low = t.name.lower()
        if any(k in t_low for k in ("singing", "vocal", "voice", "flute", "lead", "melody")):
            vocal_notes.extend(t.notes)
        elif "bass" in t_low or (32 <= t.program <= 39):
            pass  # already in grouped["bass"]
        else:
            grouped_harmony.extend(t.notes)

    if grouped_harmony:
        grouped["guitar"] = list(grouped_harmony)
        grouped["piano"] = list(grouped_harmony)
        print(f"  [auto-merge] unified {len(grouped_harmony)} harmonic notes across guitar/piano (no chorus dropouts)")
    if vocal_notes:
        grouped["flute"] = list(vocal_notes)

    if len(grouped["bass"]) < 80 and grouped_harmony:
        low_notes = [n for n in grouped_harmony if n.midi_note <= 50]
        if len(low_notes) > len(grouped["bass"]):
            grouped["bass"] = list(grouped["bass"]) + low_notes
            print(f"  [auto-balance] supplemented bass with {len(low_notes)} low accompaniment notes")

    if raw_midi:
        bpm = _midi_bpm
        grid_ms: list[int] = []
        scale_pcs: set[int] = set()
    else:
        bpm, beat_times_ms, grid_ms = detect_beat_grid(wav_path)
        _root_pc, _key_mode, key_name, scale_pcs = detect_key_and_scale(wav_path)
        print(f"Musical cleanup: BPM={bpm} | Key={key_name} | Beats={len(beat_times_ms)} | Grid={len(grid_ms)}")

    if auto_key:
        auto_shift = find_best_global_transpose((n.midi_note for n in all_raw), base_midi=42)
        transpose += auto_shift
        print(f"Auto-key shift: {auto_shift:+d} semitones (total transpose: {transpose:+d})")

    parts: list[dict] = []
    cleaned_buckets: dict[str, list[RawNote]] = {}

    for inst in ("guitar", "bass", "flute", "piano"):
        raw = grouped.get(inst, [])
        if not raw:
            continue
        if not raw_midi:
            if inst == "bass":
                raw = clean_monophonic_part(
                    [RawNote(n.start_ms, n.end_ms, n.midi_note, max(40, 127 - n.midi_note)) for n in raw],
                    min_note_ms=max(min_note_ms, 50),
                )
            elif inst == "flute":
                raw = clean_monophonic_part(raw, min_note_ms=max(min_note_ms, 55))
            else:
                raw = clean_harmony_part(raw, min_note_ms=max(min_note_ms, 50), max_poly=max_poly or 4)
            raw = quantize_notes_to_grid(raw, grid_ms, strength=0.55, max_shift_ms=35)
        cleaned_buckets[inst] = raw
        prof = INSTRUMENT_PROFILES[inst]
        poly = max_poly if max_poly is not None else prof.max_poly
        events = clean_and_convert_notes(
            raw,
            base_midi=prof.base_midi,
            transpose=transpose,
            max_poly=poly,
            min_note_ms=min_note_ms,
            merge_window_ms=18,
        )
        if events:
            parts.append({"id": inst, "name": prof.name, "instrument": inst, "baseMidi": prof.base_midi, "notes": events})

    # Balanced solo: prioritize melody (flute/vocals) over harmony
    solo_raw: list[RawNote] = []
    for inst, notes in cleaned_buckets.items():
        if inst == "flute":
            solo_raw.extend(RawNote(n.start_ms, n.end_ms, n.midi_note, min(127, n.velocity + 25)) for n in notes)
        elif inst == "bass":
            solo_raw.extend(RawNote(n.start_ms, n.end_ms, n.midi_note, max(20, int(n.velocity * 0.70))) for n in notes)
        else:
            solo_raw.extend(notes)
    if not solo_raw:
        solo_raw = all_raw

    solo_events = clean_and_convert_notes(
        solo_raw,
        base_midi=INSTRUMENT_PROFILES["guitar"].base_midi,
        transpose=transpose,
        max_poly=max_poly if max_poly is not None else 4,
        min_note_ms=min_note_ms,
    )
    if solo_events:
        parts.append({"id": "solo", "name": "Соло (все)", "instrument": "guitar", "baseMidi": INSTRUMENT_PROFILES["guitar"].base_midi, "notes": solo_events})

    return {
        "version": 1,
        "title": title,
        "source": "yourmt3-raw" if raw_midi else "yourmt3",
        "bpm": bpm,
        "durationMs": compute_duration_ms(parts),
        "parts": parts,
    }


def _pick_files_dialog() -> list[Path]:
    try:
        import tkinter as tk
        from tkinter import filedialog

        root = tk.Tk()
        root.withdraw()
        root.attributes("-topmost", True)
        selected = filedialog.askopenfilenames(
            title="Выберите аудио для YourMT3+ (RTX 5080)",
            filetypes=[
                ("Аудио файлы", "*.mp3 *.wav *.ogg *.flac *.m4a"),
                ("Все файлы", "*.*"),
            ],
        )
        root.destroy()
        return [Path(p) for p in selected]
    except Exception as exc:
        print(f"Не удалось открыть окно выбора файлов: {exc}")
        return []


def main() -> None:
    sys.stdout.reconfigure(encoding="utf-8")
    sys.stderr.reconfigure(encoding="utf-8")

    parser = argparse.ArgumentParser(description="Convert audio to Samosbor multi-part JSON using YourMT3+ (GPU).")
    parser.add_argument("inputs", nargs="*", type=Path, help="Input .mp3/.wav/.ogg/.flac/.m4a file(s)")
    parser.add_argument("--title", type=str, default=None, help="Override song title (single file only)")
    parser.add_argument("--transpose", type=int, default=0, help="Global semitone shift")
    parser.add_argument("--auto-key", action="store_true", help="Automatically shift global key for best range fit")
    parser.add_argument("--raw-midi", action="store_true", help="Skip beat quantization and scale cleanup")
    parser.add_argument("--model", choices=list(MODEL_SPECS.keys()), default="moe_nops", help="YourMT3+ checkpoint variant")
    parser.add_argument("--device", choices=["auto", "cuda", "cpu"], default="auto", help="Compute device")
    parser.add_argument("--batch-size", type=int, default=8, help="GPU segment batch size")
    parser.add_argument("--max-poly", type=int, default=None, help="Override max simultaneous notes per chord")
    parser.add_argument("--min-note-ms", type=int, default=55, help="Minimum note length in ms")
    parser.add_argument("--force", action="store_true", help="Ignore cached YourMT3+ MIDI and re-run inference")
    parser.add_argument("--out-dir", type=Path, default=DEFAULT_OUT_DIR, help="Output directory for JSON")
    parser.add_argument("--no-install", action="store_true", help="Do not copy JSON to Minecraft songs folder")
    args = parser.parse_args()

    inputs: list[Path] = list(args.inputs)
    if not inputs:
        print("Файлы не переданы — открываю окно выбора аудио...")
        inputs = _pick_files_dialog()
        if not inputs:
            print("Файлы не выбраны.")
            return

    if len(inputs) > 1 and args.title is not None:
        args.title = None

    device = _detect_device(args.device)
    model = None
    ok = 0
    failed = 0

    for src in inputs:
        print(f"\n=== YourMT3+: {src.name} ===")
        try:
            if not src.is_file():
                raise FileNotFoundError(f"Файл не найден: {src}")
            if src.suffix.lower() not in AUDIO_EXTS:
                raise ValueError(f"Неподдерживаемый формат '{src.suffix}'. Для .mid используй convert_song.bat.")

            sha = _file_sha256_short(src)
            wav_path = _decode_to_wav(src, CACHE_DIR / sha / "input.wav")
            cached_midi = CACHE_DIR / sha / f"{args.model}.mid"

            if not cached_midi.is_file() or args.force:
                if model is None:
                    print(f"Loading YourMT3+ ({args.model}) on {device}...")
                    model = _load_yourmt3(args.model, device)
                _run_yourmt3_to_midi(model, wav_path, cached_midi, device=device, batch_size=args.batch_size)
            else:
                print(f"Using cached YourMT3+ MIDI: {cached_midi}")

            song_title = args.title.strip() if args.title and args.title.strip() else f"{src.stem} (YourMT3)"
            song = _convert_midi_tracks_to_song(
                cached_midi,
                wav_path,
                title=song_title,
                transpose=args.transpose,
                auto_key=args.auto_key,
                raw_midi=args.raw_midi,
                max_poly=args.max_poly,
                min_note_ms=args.min_note_ms,
            )

            slug = slugify_filename(song["title"])
            out_path = args.out_dir / f"{slug}.json"
            write_song_json(song, out_path)
            dur_sec = song["durationMs"] // 1000
            parts_summary = ", ".join(f"{p['id']}={len(p['notes'])}" for p in song["parts"])
            print(f"Saved: {out_path} ({dur_sec // 60}:{dur_sec % 60:02d}, bpm={song['bpm']}, {parts_summary})")

            if not args.no_install:
                mc_songs_dir = resolve_mc_songs_dir()
                if mc_songs_dir is not None:
                    mc_songs_dir.mkdir(parents=True, exist_ok=True)
                    dest = mc_songs_dir / out_path.name
                    shutil.copy2(out_path, dest)
                    print(f"Installed to Minecraft: {dest}")
            ok += 1
        except Exception as exc:
            failed += 1
            print(f"[ОШИБКА] {src.name}: {exc}", file=sys.stderr)

    print(f"\nГотово: успешно={ok}, ошибок={failed}")
    if failed > 0 and ok == 0:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
