from __future__ import annotations

import argparse
import json
import os
import shutil
import subprocess
import sys
from pathlib import Path

ROOT_DIR = Path(__file__).resolve().parent.parent
MODS_PACK_DIR = ROOT_DIR / "mods"
SONGS_PACK_DIR = ROOT_DIR / "songs"
VENV_DIR = ROOT_DIR / ".venv"
CONFIG_FILE = ROOT_DIR / "converter_config.json"


def find_minecraft_dirs() -> list[Path]:
    appdata = Path(os.environ.get("APPDATA", ""))
    candidates: list[Path] = []
    if not appdata.is_dir():
        return candidates

    patterns = [
        appdata / "PrismLauncher" / "instances",
        appdata / "MultiMC" / "instances",
    ]
    for base in patterns:
        if base.is_dir():
            for inst in sorted(base.iterdir()):
                if not inst.is_dir():
                    continue
                for sub in ("minecraft", ".minecraft"):
                    mc = inst / sub
                    if mc.is_dir() and (mc / "mods").is_dir():
                        candidates.append(mc)
                        break

    modrinth = appdata / "ModrinthApp" / "profiles"
    if modrinth.is_dir():
        for prof in sorted(modrinth.iterdir()):
            if prof.is_dir() and (prof / "mods").is_dir():
                candidates.append(prof)

    vanilla = appdata / ".minecraft"
    if vanilla.is_dir() and (vanilla / "mods").is_dir():
        candidates.append(vanilla)

    # Deduplicate preserving order
    seen: set[str] = set()
    unique: list[Path] = []
    for c in candidates:
        key = str(c.resolve()).lower()
        if key not in seen:
            seen.add(key)
            unique.append(c)
    return unique


def pick_dir_dialog() -> Path | None:
    try:
        import tkinter as tk
        from tkinter import filedialog

        root = tk.Tk()
        root.withdraw()
        root.attributes("-topmost", True)
        selected = filedialog.askdirectory(title="Выбери папку minecraft (где лежит папка mods)")
        root.destroy()
        if selected:
            return Path(selected)
    except Exception as exc:
        print(f"[!] Не удалось открыть Проводник: {exc}")
    return None


def install_into_minecraft(mc_dir: Path) -> None:
    mods_dir = mc_dir / "mods"
    songs_dir = mc_dir / "config" / "samosbor-music" / "songs"
    mods_dir.mkdir(parents=True, exist_ok=True)
    songs_dir.mkdir(parents=True, exist_ok=True)

    # Install our mod (replacing older versions)
    if MODS_PACK_DIR.is_dir():
        our_jars = sorted(MODS_PACK_DIR.glob("samosbor-music-player-*.jar"))
        if our_jars:
            for old in mods_dir.glob("samosbor-music-player-*.jar"):
                old.unlink()
            for jar in our_jars:
                shutil.copy2(jar, mods_dir / jar.name)
                print(f"  [+] Мод установлен: {mods_dir / jar.name}")

        # Install AriKeys only if not already present
        arikeys_jars = sorted(MODS_PACK_DIR.glob("arikeys-fabric-*.jar"))
        has_arikeys = any(mods_dir.glob("arikeys*.jar"))
        if arikeys_jars and not has_arikeys:
            for jar in arikeys_jars:
                shutil.copy2(jar, mods_dir / jar.name)
                print(f"  [+] AriKeys установлен: {mods_dir / jar.name}")
        elif has_arikeys:
            print("  [=] AriKeys уже стоит в mods — пропускаю.")

    # Copy ready songs
    copied_songs = 0
    if SONGS_PACK_DIR.is_dir():
        for song in sorted(SONGS_PACK_DIR.glob("*.json")):
            shutil.copy2(song, songs_dir / song.name)
            copied_songs += 1
        print(f"  [+] Скопировано готовых песен: {copied_songs} -> {songs_dir}")

    # Remember Minecraft path for convert_song.bat
    CONFIG_FILE.write_text(
        json.dumps({"minecraft_dir": str(mc_dir)}, ensure_ascii=False, indent=2),
        encoding="utf-8",
    )
    print(f"  [+] Папка привязана в {CONFIG_FILE.name}")


def setup_venv(full_audio: bool) -> None:
    if full_audio and sys.version_info[:2] > (3, 12):
        print(
            f"[!] Обнаружен Python {sys.version_info.major}.{sys.version_info.minor}. "
            "Для полного режима (MP3/WAV) рекомендуется Python 3.11 — на более новых версиях "
            "установщик может не найти готовые колёса библиотек."
        )

    venv_py = VENV_DIR / "Scripts" / "python.exe"
    if not venv_py.is_file():
        print(f"\nСоздаю виртуальное окружение в {VENV_DIR}...")
        res = subprocess.run([sys.executable, "-m", "venv", str(VENV_DIR)])
        if res.returncode != 0 or not venv_py.is_file():
            raise RuntimeError("Не удалось создать .venv")

    print("Обновляю pip и wheel...")
    subprocess.run([str(venv_py), "-m", "pip", "install", "--upgrade", "pip", "wheel"], check=True)

    if not full_audio:
        print("\nУстанавливаю зависимости для MIDI и Guitar Pro (mido, PyGuitarPro)...")
        subprocess.run([str(venv_py), "-m", "pip", "install", "mido", "PyGuitarPro"], check=True)
        print("\n[+] Конвертер MIDI / Guitar Pro готов! Перетаскивай .mid / .gp3 / .gp4 / .gp5 на convert_song.bat.")
        return

    print("\nУстанавливаю полный набор (MIDI + Guitar Pro + MP3/WAV через Demucs и Basic Pitch ONNX)...")
    print("Это может занять несколько минут (скачается ~1.5 ГБ библиотек).")
    subprocess.run(
        [
            str(venv_py), "-m", "pip", "install",
            "mido", "PyGuitarPro", "numpy<2", "scipy", "soundfile", "librosa",
            "onnxruntime", "pretty-midi", "resampy", "scikit-learn",
            "typing-extensions", "demucs", "torch", "torchaudio", "mir_eval",
        ],
        check=True,
    )
    subprocess.run([str(venv_py), "-m", "pip", "install", "--no-deps", "basic-pitch"], check=True)

    if shutil.which("ffmpeg") is None:
        print("\n[!] FFmpeg не найден в PATH — он нужен для декодирования MP3/OGG/M4A.")
        if shutil.which("winget") is not None:
            ans = input("Установить FFmpeg автоматически через winget? (y/n): ").strip().lower()
            if ans in ("y", "yes", "д", "да"):
                subprocess.run(["winget", "install", "-e", "--id", "Gyan.FFmpeg", "--accept-source-agreements", "--accept-package-agreements"])
        else:
            print("Установи FFmpeg вручную командой: winget install Gyan.FFmpeg")
    else:
        print(f"  [=] FFmpeg найден: {shutil.which('ffmpeg')}")

    print("\n[+] Полный конвертер готов! Перетаскивай .mid / .mp3 / .wav / .ogg / .flac на convert_song.bat.")


def run_check() -> None:
    dirs = find_minecraft_dirs()
    print(f"Python: {sys.version.split()[0]}")
    print(f"FFmpeg: {shutil.which('ffmpeg') or 'NOT FOUND'}")
    print(f"Found Minecraft dirs: {len(dirs)}")
    for d in dirs:
        print(f"  - {d}")
    print(f"Pack mods: {[p.name for p in sorted(MODS_PACK_DIR.glob('*.jar'))] if MODS_PACK_DIR.is_dir() else []}")
    print(f"Pack songs: {len(list(SONGS_PACK_DIR.glob('*.json'))) if SONGS_PACK_DIR.is_dir() else 0}")


def main() -> None:
    sys.stdout.reconfigure(encoding="utf-8")
    sys.stderr.reconfigure(encoding="utf-8")

    parser = argparse.ArgumentParser()
    parser.add_argument("--check", action="store_true", help="Run non-interactive environment check")
    args = parser.parse_args()

    if args.check:
        run_check()
        return

    print("=" * 56)
    print("  Самосбор: Музыка — Мастер установки")
    print("=" * 56)
    print(f"Python: {sys.version.split()[0]} ({sys.executable})")
    print()

    # Step 1: Minecraft folder
    print("ШАГ 1. Установка мода и готовых песен в Minecraft (26.3 Fabric)")
    found = find_minecraft_dirs()
    if found:
        print("Найдены папки Minecraft:")
        for idx, p in enumerate(found, 1):
            print(f"  [{idx}] {p}")
    else:
        print("Папки Minecraft не найдены автоматически.")
    print("  [B] Выбрать папку вручную (Проводник)")
    print("  [S] Пропустить этот шаг")

    chosen: Path | None = None
    while True:
        raw = input("\nВыбор (номер / B / S): ").strip().lower()
        if raw in ("s", "skip", "п"):
            break
        if raw in ("b", "в"):
            picked = pick_dir_dialog()
            if picked is not None:
                chosen = picked
                break
            continue
        if raw.isdigit():
            num = int(raw)
            if 1 <= num <= len(found):
                chosen = found[num - 1]
                break
        print("Введи номер из списка, B или S.")

    if chosen is not None:
        print(f"\nУстанавливаю в: {chosen}")
        install_into_minecraft(chosen)
    else:
        print("Шаг установки в Minecraft пропущен.")

    # Step 2: Converter dependencies
    print("\n" + "-" * 56)
    print("ШАГ 2. Установка конвертера песен (convert_song.bat)")
    print("  [1] Только MIDI (.mid / .midi) — быстро, ~5 секунд")
    print("  [2] Полный: MIDI + MP3/WAV/OGG/FLAC (Demucs + Basic Pitch, ~1.5 ГБ)")
    print("  [3] Пропустить (достаточно готовых песен .json)")

    while True:
        choice = input("\nВыбор (1 / 2 / 3): ").strip()
        if choice == "1":
            setup_venv(full_audio=False)
            break
        if choice == "2":
            setup_venv(full_audio=True)
            break
        if choice == "3":
            print("Установка конвертера пропущена.")
            break
        print("Введи 1, 2 или 3.")

    print("\n" + "=" * 56)
    print("  Готово! Запускай Minecraft и жми ; чтобы открыть меню.")
    print("=" * 56)


if __name__ == "__main__":
    main()
