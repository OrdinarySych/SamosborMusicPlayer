from __future__ import annotations

from pathlib import Path
from zipfile import ZipFile, ZIP_DEFLATED
import argparse
import os
import sys

ROOT = Path(__file__).resolve().parent
MOD_JAR = ROOT / "mod" / "dist" / "samosbor-music-player-1.2.0+mc26.3.jar"
ARIKEYS_JAR = (
    Path(os.environ.get("APPDATA", ""))
    / "PrismLauncher"
    / "instances"
    / "26.3 Самосбор"
    / "minecraft"
    / "mods"
    / "arikeys-fabric-2.6.jar"
)
OUT_ZIP = ROOT / "SamosborMusicPlayer-1.2.0-Pack.zip"
PUBLIC_OUT_ZIP = ROOT / "SamosborMusicPlayer-1.2.0-Converter.zip"

CONVERTER_FILES = [
    "convert_song.py",
    "midi_converter.py",
    "gp_converter.py",
    "gpif_converter.py",
    "audio_converter.py",
    "audio_musical.py",
    "instruments.py",
    "setup_wizard.py",
]

README_TEXT = """Самосбор: Музыка — Универсальный пакет v1.2.0 (Minecraft 26.3, Fabric)
=======================================================================

В архиве:
  mods\\samosbor-music-player-1.2.0+mc26.3.jar   — наш мод (оптимизированный, без фризов)
  mods\\arikeys-fabric-2.6.jar                   — AriKeys для 26.3
  songs\\*.json                                  — готовые песни (работают сразу)
  convert_song.bat + converter\\*.py             — конвертер MIDI и MP3/WAV в партии
  install.bat                                   — автоматический мастер установки


ВАРИАНТ 1: БЫСТРЫЙ (ЕСЛИ НУЖЕН ТОЛЬКО МОД И ГОТОВЫЕ ПЕСНИ)
-----------------------------------------------------------
1. Скопируй оба .jar из папки mods\\ в папку mods твоего Minecraft 26.3 (Fabric).
   (Также должны стоять Fabric Loader и Fabric API для 26.3.)
2. Запусти игру, зайди на сервер и нажми  ;  (откроется меню музыки).
3. Перетащи нужные .json файлы из папки songs\\ прямо на окно Minecraft
   — мод сам скопирует их и обновит список.
   (В настройках AriKeys ничего вручную биндить не нужно!)


ВАРИАНТ 2: АВТОМАТИЧЕСКАЯ УСТАНОВКА + КОНВЕРТЕР (MIDI / MP3)
------------------------------------------------------------
1. Убедись, что установлен Python 3.11 (с галочкой "Add Python to PATH").
   Скачать: https://www.python.org/downloads/release/python-3119/
2. Распакуй этот архив в удобную папку (например, C:\\SamosborMusic).
3. Запусти двойным кликом  install.bat:
   - Шаг 1: выбери свою папку Minecraft (находит PrismLauncher, MultiMC, Modrinth, .minecraft)
     — скрипт сам поставит мод, AriKeys (если его нет), скопирует песни и запомнит путь.
   - Шаг 2: выбери режим конвертера:
     [1] Только MIDI (~5 секунд)
     [2] Полный: MIDI + MP3/WAV/OGG/FLAC (Demucs + Basic Pitch, ~1.5 ГБ)
     [3] Пропустить
4. Чтобы добавить новую песню:
   - convert_song.bat         — основной режим: MIDI (.mid), Guitar Pro (.gp3/.gp4/.gp5/.gpx/.gp — ЛУЧШЕЕ КАЧЕСТВО!)
                                и чистый MP3 (мягкая сетка, без вырезания хроматических аккордов, RMS-гейт вокала)
   - convert_song_chords.bat  — авто-аккорды из MP3 (чистый бой/бас по гармонии + чистая мелодия вокала)
   - convert_song_raw.bat     — старый «сырой» конвертер MP3 (без очистки)
   Просто перетащи .mid / .gp3 / .gp4 / .gp5 / .gpx / .gp / .mp3 / .wav / .ogg / .flac файл на нужный .bat
   (или запусти двойным кликом и выбери файлы в окне).
   Готовый .json появится в songs\\ и (если папка Minecraft привязана) сразу в игре!
   (В игре нажми кнопку "Обновить" в меню музыки.)


УПРАВЛЕНИЕ В ИГРЕ
-----------------
  ;               — открыть / закрыть меню музыки
  '               — быстрый Старт / Пауза
  /smusic debug   — проверка, что AriKeys отдал все 25 нот (должно быть 25/25)
  /smusic reload  — перечитать папку песен

Дополнительные клавиши можно назначить в Настройках управления -> "Самосбор: Музыка":
  - Остановить музыку
  - Синхронный старт (:05с)
  - Присоединиться к игре рядом


КАК ИГРАТЬ С ДРУЗЬЯМИ (АНСАМБЛЬ)
--------------------------------
1. Синхронный старт по часам:
   Все берут инструменты, выбирают одну песню и свою партию (Гитара / Бас / Флейта),
   и в одном 5-секундном окне жмут  "⏱ :05с"  — старт в одну и ту же миллисекунду.

2. Подхват на ходу "на слух" (без чата и /msg):
   Если друг уже играет, подойди рядом (до 28 блоков) и подожди 3–5 секунд.
   Появится плашка "♫ Рядом играют" и кнопка "⚡ <Песня> мм:сс" в меню.
   Нажми — твоя партия вступит ровно с текущей секунды!
   Кнопка  ↻  переключает припевы/повторы;  -25мс / +25мс  подстраивают ритм под пинг.

3. Точный подхват через Discord / буфер обмена:
   Играющий жмёт  "📋 Код"  и кидает строку [SM1|...] другу.
   Друг жмёт  "📥 Вставить"  (или Ctrl+V в меню мода) и мгновенно вступает в долю.
"""


PUBLIC_README_TEXT = """Самосбор: Музыка — Мод и конвертер v1.2.0 (Minecraft 26.3, Fabric)
=================================================================

В публичном архиве:
  mods\\samosbor-music-player-1.2.0+mc26.3.jar   — клиентский мод
  convert_song.bat + converter\\*.py             — конвертер Guitar Pro / MIDI / MP3
  install.bat                                   — автоматический мастер установки

Примечание: готовые песни (защищённые авторским правом) и сторонний мод
arikeys-fabric-2.6.jar в этот архив НЕ входят — AriKeys 2.6 для Minecraft 26.3
нужно установить в папку mods отдельно.


ТРЕБОВАНИЯ
----------
  - Minecraft Java 26.3
  - Fabric Loader >= 0.19.0 и Fabric API для 26.3
  - Java 25
  - AriKeys 2.6 (для Minecraft 26.3) — устанавливается отдельно
    (вручную биндить клавиши в AriKeys не нужно!)


ВАРИАНТ 1: БЫСТРЫЙ (ТОЛЬКО МОД)
-------------------------------
1. Скопируй mods\\samosbor-music-player-1.2.0+mc26.3.jar в папку mods твоего
   Minecraft 26.3 (Fabric).
2. Убедись, что в mods также стоят Fabric API для 26.3 и AriKeys 2.6.
3. Запусти игру, зайди на сервер и нажми  ;  (откроется меню музыки).
4. Перетащи свои .json или .mid файлы прямо на окно Minecraft
   — мод сам скопирует их и обновит список.


ВАРИАНТ 2: АВТОМАТИЧЕСКАЯ УСТАНОВКА + КОНВЕРТЕР (GUITAR PRO / MIDI / MP3)
-------------------------------------------------------------------------
1. Установи Python 3.11 (с галочкой "Add Python to PATH"):
   https://www.python.org/downloads/release/python-3119/
2. Распакуй этот архив в удобную папку (например, C:\\SamosborMusic).
3. Запусти двойным кликом  install.bat:
   - Шаг 1: выбери папку Minecraft (автоматически находит PrismLauncher,
     MultiMC, Modrinth, .minecraft) — скрипт поставит мод и запомнит путь.
   - Шаг 2: выбери режим конвертера:
     [1] Только MIDI и Guitar Pro (~5 секунд)
     [2] Полный: MIDI + Guitar Pro + MP3/WAV/OGG/FLAC (~1.5 ГБ)
     [3] Пропустить
4. Чтобы сконвертировать песню:
   - convert_song.bat         — основной режим: Guitar Pro (.gp3/.gp4/.gp5/.gpx/.gp),
                                MIDI (.mid/.midi) и чистый MP3 (Demucs + Basic Pitch ONNX)
   - convert_song_chords.bat  — авто-аккорды из MP3 (бой/бас по гармонии + вокал)
   - convert_song_raw.bat     — старый «сырой» режим MP3 (без очистки)
   Просто перетащи файл на нужный .bat (или запусти двойным кликом и выбери файлы).
   Готовый .json появится в songs\\ и (если папка Minecraft привязана) сразу в игре!


УПРАВЛЕНИЕ В ИГРЕ
-----------------
  ;               — открыть / закрыть меню музыки
  '               — быстрый Старт / Пауза
  /smusic debug   — проверка, что AriKeys отдал все 25 нот (должно быть 25/25)
  /smusic reload  — перечитать папку песен

Дополнительные клавиши в Настройках управления -> "Самосбор: Музыка":
  - Остановить музыку
  - Синхронный старт (:05с)
  - Присоединиться к игре рядом


КАК ИГРАТЬ С ДРУЗЬЯМИ (АНСАМБЛЬ)
--------------------------------
1. Синхронный старт по UTC-часам:
   Все выбирают одну песню и свою партию (Гитара / Бас / Флейта) и в одном
   5-секундном окне жмут  "⏱ :05с"  — старт в одну и ту же миллисекунду.

2. Подхват на ходу "на слух" (до 28 блоков, без чата и /msg):
   Подойди к играющему и подожди 3–5 секунд. Появится плашка "♫ Рядом играют"
   и кнопка "⚡ <Песня> мм:сс" в меню. Кнопка  ↻  переключает припевы/повторы;
   -25мс / +25мс  подстраивают ритм под пинг.

3. Точный подхват через Discord / буфер обмена:
   Играющий жмёт  "📋 Код"  и скидывает строку [SM1|...] другу.
   Друг жмёт  "📥 Вставить"  (или Ctrl+V в меню мода) и мгновенно вступает в долю.
"""


def assert_ascii_crlf(data: bytes, name: str) -> None:
    if not all(b < 128 for b in data):
        raise ValueError(f"{name} contains non-ASCII bytes")
    bare_lf = data.count(b"\n") - data.count(b"\r\n")
    if bare_lf != 0:
        raise ValueError(f"{name} contains {bare_lf} bare LF line endings")


def main() -> None:
    sys.stdout.reconfigure(encoding="utf-8")

    parser = argparse.ArgumentParser(description="Build Samosbor Music Player release archive")
    parser.add_argument(
        "--public",
        action="store_true",
        help="Build clean public converter ZIP without AriKeys jar or copyrighted songs",
    )
    args = parser.parse_args()

    if not MOD_JAR.is_file():
        raise FileNotFoundError(f"Missing built mod jar: {MOD_JAR}")

    install_bat = ROOT / "install.bat"
    convert_bat = ROOT / "convert_song.bat"
    convert_chords_bat = ROOT / "convert_song_chords.bat"
    convert_raw_bat = ROOT / "convert_song_raw.bat"
    assert_ascii_crlf(install_bat.read_bytes(), "install.bat")
    assert_ascii_crlf(convert_bat.read_bytes(), "convert_song.bat")
    assert_ascii_crlf(convert_chords_bat.read_bytes(), "convert_song_chords.bat")
    assert_ascii_crlf(convert_raw_bat.read_bytes(), "convert_song_raw.bat")

    if args.public:
        with ZipFile(PUBLIC_OUT_ZIP, "w", compression=ZIP_DEFLATED) as zf:
            zf.writestr("ИНСТРУКЦИЯ.txt", PUBLIC_README_TEXT.replace("\n", "\r\n").encode("utf-8"))
            zf.write(install_bat, "install.bat")
            zf.write(convert_bat, "convert_song.bat")
            zf.write(convert_chords_bat, "convert_song_chords.bat")
            zf.write(convert_raw_bat, "convert_song_raw.bat")
            zf.write(MOD_JAR, f"mods/{MOD_JAR.name}")
            for name in CONVERTER_FILES:
                src = ROOT / "converter" / name
                if not src.is_file():
                    raise FileNotFoundError(f"Missing converter file: {src}")
                zf.write(src, f"converter/{name}")
        print(f"Created {PUBLIC_OUT_ZIP} ({PUBLIC_OUT_ZIP.stat().st_size} bytes, public converter pack)")
        return

    if not ARIKEYS_JAR.is_file():
        raise FileNotFoundError(f"Missing AriKeys jar: {ARIKEYS_JAR}")

    songs = sorted((ROOT / "songs").glob("*.json"))
    if not songs:
        raise RuntimeError(f"No songs found in {ROOT / 'songs'}")

    with ZipFile(OUT_ZIP, "w", compression=ZIP_DEFLATED) as zf:
        zf.writestr("ИНСТРУКЦИЯ.txt", README_TEXT.replace("\n", "\r\n").encode("utf-8"))
        zf.write(install_bat, "install.bat")
        zf.write(convert_bat, "convert_song.bat")
        zf.write(convert_chords_bat, "convert_song_chords.bat")
        zf.write(convert_raw_bat, "convert_song_raw.bat")
        zf.write(MOD_JAR, f"mods/{MOD_JAR.name}")
        zf.write(ARIKEYS_JAR, f"mods/{ARIKEYS_JAR.name}")
        for name in CONVERTER_FILES:
            src = ROOT / "converter" / name
            if not src.is_file():
                raise FileNotFoundError(f"Missing converter file: {src}")
            zf.write(src, f"converter/{name}")
        for song in songs:
            zf.write(song, f"songs/{song.name}")

    print(f"Created {OUT_ZIP} ({OUT_ZIP.stat().st_size} bytes, {len(songs)} songs)")


if __name__ == "__main__":
    main()
