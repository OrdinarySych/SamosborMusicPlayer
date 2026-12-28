from __future__ import annotations

import argparse
import json
import os
import shutil
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from instruments import slugify_filename, write_song_json
from midi_converter import convert_midi_to_song, inspect_midi

ROOT_DIR = Path(__file__).resolve().parent.parent
DEFAULT_OUT_DIR = ROOT_DIR / "songs"
CONVERTER_CONFIG_FILE = ROOT_DIR / "converter_config.json"
LEGACY_MC_DIR = (
    Path(os.environ.get("APPDATA", ""))
    / "PrismLauncher"
    / "instances"
    / "26.3 Самосбор"
    / "minecraft"
)

MIDI_EXTS = {".mid", ".midi"}
GP_EXTS = {".gp3", ".gp4", ".gp5"}
GPIF_EXTS = {".gpx", ".gp"}
AUDIO_EXTS = {".mp3", ".wav", ".ogg", ".flac", ".m4a"}


def resolve_mc_songs_dir() -> Path | None:
    if CONVERTER_CONFIG_FILE.is_file():
        try:
            data = json.loads(CONVERTER_CONFIG_FILE.read_text(encoding="utf-8"))
            raw = data.get("minecraft_dir", "")
            if raw:
                mc_dir = Path(raw)
                if mc_dir.is_dir():
                    return mc_dir / "config" / "samosbor-music" / "songs"
        except Exception as exc:
            print(f"[!] Не удалось прочитать converter_config.json: {exc}")
    if LEGACY_MC_DIR.is_dir():
        return LEGACY_MC_DIR / "config" / "samosbor-music" / "songs"
    return None


def _pick_files_dialog() -> list[Path]:
    try:
        import tkinter as tk
        from tkinter import filedialog

        root = tk.Tk()
        root.withdraw()
        root.attributes("-topmost", True)
        selected = filedialog.askopenfilenames(
            title="Выберите песни для конвертации (Самосбор: Музыка)",
            filetypes=[
                ("Музыка (MIDI / Guitar Pro / аудио)", "*.mid *.midi *.gp3 *.gp4 *.gp5 *.gpx *.gp *.mp3 *.wav *.ogg *.flac *.m4a"),
                ("Guitar Pro файлы", "*.gp3 *.gp4 *.gp5 *.gpx *.gp"),
                ("MIDI файлы", "*.mid *.midi"),
                ("Аудио файлы", "*.mp3 *.wav *.ogg *.flac *.m4a"),
                ("Все файлы", "*.*"),
            ],
        )
        root.destroy()
        return [Path(p) for p in selected]
    except Exception as exc:
        print(f"Не удалось открыть окно выбора файлов: {exc}")
        return []


def _convert_one(src: Path, args: argparse.Namespace) -> None:
    if not src.is_file():
        raise FileNotFoundError(f"Файл не найден: {src}")

    ext = src.suffix.lower()
    if ext in MIDI_EXTS:
        if args.inspect:
            inspect_midi(src)
            return
        song = convert_midi_to_song(
            src,
            title=args.title,
            transpose=args.transpose,
            auto_key=args.auto_key,
            map_spec=args.map,
            max_poly=args.max_poly,
            min_note_ms=args.min_note_ms if args.min_note_ms is not None else 45,
        )
    elif ext in GP_EXTS:
        from gp_converter import convert_gp_to_song, inspect_gp
        if args.inspect:
            inspect_gp(src)
            return
        song = convert_gp_to_song(
            src,
            title=args.title,
            transpose=args.transpose,
            auto_key=args.auto_key,
            map_spec=args.map,
            max_poly=args.max_poly,
            min_note_ms=args.min_note_ms if args.min_note_ms is not None else 45,
        )
    elif ext in GPIF_EXTS:
        from gpif_converter import convert_gpif_to_song, inspect_gpif
        if args.inspect:
            inspect_gpif(src)
            return
        song = convert_gpif_to_song(
            src,
            title=args.title,
            transpose=args.transpose,
            auto_key=args.auto_key,
            map_spec=args.map,
            max_poly=args.max_poly,
            min_note_ms=args.min_note_ms if args.min_note_ms is not None else 45,
        )
    elif ext in AUDIO_EXTS:
        if args.inspect:
            print("Режим --inspect поддерживается для MIDI и Guitar Pro файлов.")
            return
        from audio_converter import convert_audio_to_song
        song = convert_audio_to_song(
            src,
            title=args.title,
            transpose=args.transpose,
            auto_key=args.auto_key,
            max_poly=args.max_poly,
            min_note_ms=args.min_note_ms if args.min_note_ms is not None else 60,
            audio_mode=args.audio_mode,
        )
    else:
        raise ValueError(f"Неподдерживаемый формат '{ext}'. Поддерживаются: {sorted(MIDI_EXTS | GP_EXTS | GPIF_EXTS | AUDIO_EXTS)}")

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
        else:
            print(
                "Папка Minecraft не привязана. Перетащи готовый .json из папки songs\\ "
                "прямо в окно игры (при открытом меню ;) или запусти install.bat, чтобы привязать папку."
            )


def main() -> None:
    sys.stdout.reconfigure(encoding="utf-8")
    sys.stderr.reconfigure(encoding="utf-8")

    parser = argparse.ArgumentParser(description="Convert MIDI or Audio songs into Samosbor Music Player JSON.")
    parser.add_argument("inputs", nargs="*", type=Path, help="Input .mid/.midi/.mp3/.wav/.ogg/.flac file(s)")
    parser.add_argument("--title", type=str, default=None, help="Override song title (single file only)")
    parser.add_argument("--transpose", type=int, default=0, help="Global semitone shift")
    parser.add_argument("--auto-key", action="store_true", help="Automatically shift global key for best range fit")
    parser.add_argument("--map", type=str, default=None, help="Manual MIDI track map, e.g. 'guitar=1,2 bass=3 flute=4'")
    parser.add_argument("--inspect", action="store_true", help="Inspect MIDI tracks and exit")
    parser.add_argument("--max-poly", type=int, default=None, help="Override max simultaneous notes per chord")
    parser.add_argument("--min-note-ms", type=int, default=None, help="Minimum note length in milliseconds")
    parser.add_argument(
        "--audio-mode",
        choices=["clean", "chords", "raw"],
        default="clean",
        help="Audio conversion mode: clean (quantized+scale+mono), chords (auto-chords+melody), raw (original)",
    )
    parser.add_argument("--out-dir", type=Path, default=DEFAULT_OUT_DIR, help="Output directory for JSON")
    parser.add_argument("--no-install", action="store_true", help="Do not copy JSON to PrismLauncher instance")
    args = parser.parse_args()

    inputs: list[Path] = list(args.inputs)
    if not inputs:
        print("Файлы не переданы — открываю окно выбора файлов...")
        inputs = _pick_files_dialog()
        if not inputs:
            print("Файлы не выбраны. Перетащи .mid / .mp3 / .wav / .ogg / .flac файл на convert_song.bat или выбери его в окне.")
            return

    if len(inputs) > 1 and args.title is not None:
        args.title = None

    ok = 0
    failed = 0
    for src in inputs:
        print(f"\n=== Конвертация: {src.name} ===")
        try:
            _convert_one(src, args)
            ok += 1
        except Exception as exc:
            failed += 1
            print(f"[ОШИБКА] {src.name}: {exc}", file=sys.stderr)

    print(f"\nГотово: успешно={ok}, ошибок={failed}")
    if failed > 0 and ok == 0:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
