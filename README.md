# Samosbor Music Player

[![Minecraft](https://img.shields.io/badge/Minecraft-26.3-5fd38d?style=flat-square)](https://github.com/OrdinarySych/SamosborMusicPlayer/releases/latest)
[![Fabric](https://img.shields.io/badge/Fabric-Loader%20%E2%89%A50.19-e5a93c?style=flat-square)](https://fabricmc.net/)
[![Java](https://img.shields.io/badge/Java-25-4c8bf5?style=flat-square)](https://adoptium.net/)
[![Release](https://img.shields.io/badge/Release-v1.2.1-orange?style=flat-square)](https://github.com/OrdinarySych/SamosborMusicPlayer/releases/tag/v1.2.1)
[![License](https://img.shields.io/badge/License-MIT-lightgrey?style=flat-square)](LICENSE)

Клиентский мод для Minecraft **26.3 (Fabric)** и конвертер песен для игры на музыкальных инструментах на сервере **Самосбор Майнкрафт** (с интеграцией **AriKeys 2.6**).

🌐 **Сайт мода (с интерактивной 25-нотной клавиатурой):** [ordinarysych.github.io/SamosborMusicPlayer](https://ordinarysych.github.io/SamosborMusicPlayer/)

---

## Скачать (v1.2.1)

Актуальные файлы публикуются в разделе **[Releases](https://github.com/OrdinarySych/SamosborMusicPlayer/releases/latest)**:

| Файл | Назначение |
| --- | --- |
| [`samosbor-music-player-1.2.1+mc26.3.jar`](https://github.com/OrdinarySych/SamosborMusicPlayer/releases/download/v1.2.1/samosbor-music-player-1.2.1+mc26.3.jar) | Только клиентский мод (кинуть в `mods/`). |
| [`SamosborMusicPlayer-1.2.1-Converter.zip`](https://github.com/OrdinarySych/SamosborMusicPlayer/releases/download/v1.2.1/SamosborMusicPlayer-1.2.1-Converter.zip) | Мод + мастер установки `install.bat` + конвертер Guitar Pro / MIDI / MP3. |

> **Важно:** готовые песни (защищённые авторским правом) и сторонний мод `arikeys-fabric-2.6.jar` в публичный репозиторий и релиз не включены — AriKeys устанавливается отдельно.

---

## Требования

- **Minecraft Java** `26.3`
- **Fabric Loader** `>= 0.19.0` и **Fabric API** для `26.3`
- **Java** `25`
- **AriKeys** `2.6` (для Minecraft `26.3`) — **вручную биндить 25 клавиш в настройках AriKeys не нужно**, мод отправляет ноты напрямую через API.
- Для конвертера: **Python 3.11** (галочка *Add Python to PATH*). Для режима MP3/WAV/OGG/FLAC также нужен **FFmpeg**.

---

## Возможности

### Инструменты сервера Самосбор
- Поддержка диапазона **25 хроматических нот** (`F#3–F#5`) с автоматической октавной подгонкой:
  - **Гитара «Елисей»** (`guitar`)
  - **Бас-гитара «Tiner»** (`bass`)
  - **Флейта «фальшь»** (`flute`)
  - **Пианино** (`piano`, задел на будущее)
- Автоматическое переключение партии при смене инструмента в руке (выключается кнопкой `Автовыбор:✓/×` в меню или командой `/smusic autoswitch`; не сбивает партию на паузе при повторном взятии того же инструмента).
- Отсутствие фризов: загрузка библиотеки и распознавание нот рядом работают в отдельных фоновых потоках (`0 мс` нагрузки на основной поток), а проигрыватель использует монотонные часы с защитой от дрифта и скачков.

### Игровое меню (`;`)
- Живой поиск, фильтры (`Все` / `★` / `MID/GP` / `MP3`), избранное и удаление в 2 клика (`✕` → `Точно?`).
- Выбор партии, пауза/стоп/следующий трек, интерактивная полоса перемотки.
- Скорость воспроизведения и транспозиция (`±1` полутон и `±12` октава).
- Режимы: один раз (`1×`), повтор (`↻`), следующий трек (`⏭`).
- **Drag & Drop** файлов `.json` и `.mid` прямо на окно Minecraft — мод сам копирует их в папку песен и обновляет список.
- Компактный HUD-оверлей в правом верхнем углу.

### 3 способа играть в ансамбле
1. **Синхронный старт по UTC-часам (`⏱ :05с`)** — все музыканты выбирают одну песню, свою партию и в одном 5-секундном окне нажимают кнопку синхронного старта.
2. **Подхват на ходу «на слух» (`LiveSongMatcher`)** — подойдите к играющему (до 28 блоков) и подождите 3–5 секунд. Появится плашка `♫ Рядом играют` и кнопка быстрого присоединения прямо с текущей секунды. Кнопка `↻` переключает припевы/повторы, а `-25мс / +25мс` подстраивают тайминг под пинг.
3. **Подхват по коду через Discord / буфер обмена** — играющий нажимает `📋 Код` и отправляет строку вида `[SM1|<hash>|<posMs>|<epochMs>|<speed>|<transpose>]`. Друг жмёт `📥 Вставить` (или `Ctrl+V` в меню мода) и мгновенно вступает в долю.

### Конвертер песен
- **Guitar Pro (`.gp3`, `.gp4`, `.gp5`, `.gpx`, `.gp`)** — лучшее качество партий (учитываются репризы, лиги и смены темпа; для `.gpx`/`.gp` встроен собственный парсер `BCFZ`/`BCFS` и `score.gpif`).
- **MIDI (`.mid`, `.midi`)** — с автоматическим восстановлением повреждённых `MTrk`-чанков.
- **Аудио (`.mp3`, `.wav`, `.ogg`, `.flac`)**:
  - `convert_song.bat` (`clean`, по умолчанию) — разделение стемов (Demucs) + Basic Pitch ONNX, мягкая квантизация, сохранение хроматических аккордов и RMS-гейт против протекания гитары в вокал.
  - `convert_song_chords.bat` (`chords`) — генерация чистого боя/баса по гармонии + чистая мелодия вокала.
  - `convert_song_raw.bat` (`raw`) — старый «сырой» режим без очистки.
  - `convert_song_yourmt3.bat` — опциональный GPU-режим на базе **YourMT3+** (требует отдельной установки `.venv-yourmt3` и весов модели).

---

## Установка

### Вариант 1: только мод
1. Скачайте [`samosbor-music-player-1.2.1+mc26.3.jar`](https://github.com/OrdinarySych/SamosborMusicPlayer/releases/download/v1.2.1/samosbor-music-player-1.2.1+mc26.3.jar) и поместите в папку `mods/` вашего клиента Minecraft `26.3` (Fabric).
2. Убедитесь, что в `mods/` также установлены **Fabric API** для `26.3` и **AriKeys `2.6`**.
3. Запустите игру, зайдите на сервер и нажмите **`;`** — откроется меню музыки.
4. Перетащите свои `.json` или `.mid` файлы прямо в окно Minecraft.

### Вариант 2: мод + конвертер (Windows)
1. Установите [Python 3.11](https://www.python.org/downloads/release/python-3119/) (обязательно с галочкой **Add Python to PATH**).
2. Скачайте и распакуйте [`SamosborMusicPlayer-1.2.1-Converter.zip`](https://github.com/OrdinarySych/SamosborMusicPlayer/releases/download/v1.2.1/SamosborMusicPlayer-1.2.1-Converter.zip) в удобную папку (например, `C:\SamosborMusic`).
3. Запустите **`install.bat`**:
   - **Шаг 1:** выберите папку Minecraft (мастер автоматически находит PrismLauncher, MultiMC, Modrinth App и `.minecraft`), установит мод и запомнит путь.
   - **Шаг 2:** выберите набор конвертера: `[1]` только MIDI и Guitar Pro (~5 сек) или `[2]` полный с MP3/WAV/OGG/FLAC (~1.5 ГБ).
4. Перетащите любой `.gp3/.gp4/.gp5/.gpx/.gp/.mid/.mp3/.wav/.ogg/.flac` файл на `convert_song.bat` (или запустите двойным кликом и выберите файл). Готовый `.json` сразу окажется в `songs/` и в папке песен Minecraft.

---

## Горячие клавиши и команды

| Клавиша | Действие |
| --- | --- |
| `;` | Открыть / закрыть меню музыки |
| `'` | Быстрый Старт / Пауза |
| *(не назначена)* | Остановить музыку |
| *(не назначена)* | Синхронный старт (`:05с`) |
| *(не назначена)* | Присоединиться к игре рядом |

Все клавиши переназначаются в *Настройки → Управление → «Самосбор: Музыка»*.

| Команда | Описание |
| --- | --- |
| `/smusic` | Открыть меню мода |
| `/smusic reload` | Перечитать папку песен и обновить привязки AriKeys |
| `/smusic list` | Показать список загруженных песен |
| `/smusic play [название]` | Запустить текущую или найти песню по названию |
| `/smusic stop` | Остановить воспроизведение |
| `/smusic next` | Переключить на следующую песню |
| `/smusic autodetect` | Включить / выключить автопоиск песен рядом |
| `/smusic autoswitch` | Включить / выключить автовыбор партии по инструменту |
| `/smusic sync [5..30]` | Запустить синхронный старт по UTC-часам |
| `/smusic cue` | Синхронный старт по сигналу в чате |
| `/smusic join` | Присоединиться к распознанной рядом песне |
| `/smusic code` | Скопировать код синхронизации `[SM1\|...]` в буфер |
| `/smusic paste` | Вставить код синхронизации из буфера обмена |
| `/smusic nudge <мс>` | Сдвинуть тайминг воспроизведения (`-2000..2000` мс) |
| `/smusic debug` | Проверить связь с AriKeys (должно быть `25/25` нот) |

---

## Сборка из исходников

```bash
python mod/build.py
# Или сразу с установкой в инстанс PrismLauncher:
python mod/build.py --install
```

Сборка чистого публичного архива конвертера:

```bash
python build_friend_pack.py --public
```

### Структура репозитория

```text
├── mod/                    # Исходники Fabric-мода (Java 25, MC 26.3) и build.py
│   ├── src/main/java/ru/samosbor/music/
│   ├── src/main/resources/
│   └── test/VerifyMusicMod.java
├── converter/              # Конвертеры Guitar Pro / MIDI / Audio и setup_wizard.py
├── docs/                   # Статический сайт для GitHub Pages
├── install.bat             # Мастер установки (Windows)
├── convert_song*.bat       # Лаунчеры режимов конвертации (ASCII + CRLF)
└── build_friend_pack.py    # Сборщик архивов (локального и --public)
```

---

## Лицензия

Проект распространяется под лицензией [MIT](LICENSE).
