from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
import json
import re
from typing import Iterable


@dataclass(frozen=True)
class RawNote:
    start_ms: int
    end_ms: int
    midi_note: int
    velocity: int = 100


@dataclass(frozen=True)
class InstrumentProfile:
    id: str
    name: str
    base_midi: int
    max_poly: int


INSTRUMENT_PROFILES: dict[str, InstrumentProfile] = {
    "bass": InstrumentProfile(id="bass", name="Бас-гитара", base_midi=30, max_poly=2),
    "guitar": InstrumentProfile(id="guitar", name="Гитара", base_midi=42, max_poly=4),
    "piano": InstrumentProfile(id="piano", name="Пианино", base_midi=54, max_poly=4),
    "flute": InstrumentProfile(id="flute", name="Флейта", base_midi=66, max_poly=2),
}

NOTE_NAMES_25 = [
    "F#3", "G3", "G#3", "A3", "A#3", "B3",
    "C4", "C#4", "D4", "D#4", "E4", "F4",
    "F#4", "G4", "G#4", "A4", "A#4", "B4",
    "C5", "C#5", "D5", "D#5", "E5", "F5",
    "F#5",
]


def fold_note_to_step(midi_note: int, base_midi: int, transpose: int = 0) -> int:
    step = (midi_note + transpose) - base_midi
    while step < 0:
        step += 12
    while step > 24:
        step -= 12
    return step


def find_best_global_transpose(midi_notes: Iterable[int], base_midi: int = 42) -> int:
    notes = list(midi_notes)
    if not notes:
        return 0
    best_shift = 0
    best_score = -1
    for shift in range(-6, 6):
        in_range = sum(1 for n in notes if base_midi <= n + shift <= base_midi + 24)
        score = in_range * 100 - abs(shift)
        if score > best_score:
            best_score = score
            best_shift = shift
    return best_shift


def clean_and_convert_notes(
    raw_notes: list[RawNote],
    base_midi: int,
    transpose: int = 0,
    max_poly: int = 4,
    min_note_ms: int = 45,
    merge_window_ms: int = 20,
    max_duration_ms: int = 2500,
    min_velocity: int = 1,
) -> list[dict[str, int]]:
    filtered = [
        n for n in raw_notes
        if (n.end_ms - n.start_ms) >= min_note_ms and n.velocity >= min_velocity
    ]
    if not filtered:
        return []

    filtered.sort(key=lambda n: (n.start_ms, -n.velocity, -n.midi_note))

    events: list[dict[str, int]] = []
    last_time_for_step: dict[int, int] = {}

    i = 0
    total = len(filtered)
    while i < total:
        group_start = filtered[i].start_ms
        group: list[RawNote] = []
        while i < total and (filtered[i].start_ms - group_start) <= merge_window_ms:
            group.append(filtered[i])
            i += 1

        # Prioritize stronger velocity and clearer melody/bass depending on polyphony
        group.sort(key=lambda n: (-n.velocity, -n.midi_note))

        used_steps: set[int] = set()
        for n in group:
            if len(used_steps) >= max_poly:
                break
            step = fold_note_to_step(n.midi_note, base_midi, transpose)
            if step in used_steps:
                continue
            # Avoid micro-jitter duplicate hits of the exact same pitch
            prev_t = last_time_for_step.get(step)
            if prev_t is not None and (group_start - prev_t) < 35:
                continue
            dur = max(45, min(max_duration_ms, n.end_ms - n.start_ms))
            events.append({"t": int(max(0, group_start)), "n": int(step), "d": int(dur)})
            used_steps.add(step)
            last_time_for_step[step] = int(max(0, group_start))

    events.sort(key=lambda e: (e["t"], e["n"]))
    return events


def slugify_filename(title: str) -> str:
    cleaned = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", title).strip(" .")
    cleaned = re.sub(r"\s+", " ", cleaned)
    if not cleaned:
        cleaned = "song"
    return cleaned[:100]


def compute_duration_ms(parts: list[dict]) -> int:
    max_end = 0
    for part in parts:
        for ev in part.get("notes", []):
            end = ev["t"] + ev["d"]
            if end > max_end:
                max_end = end
    return max_end


def write_song_json(song: dict, out_path: Path) -> Path:
    out_path.parent.mkdir(parents=True, exist_ok=True)
    text = json.dumps(song, ensure_ascii=False, indent=2)
    out_path.write_text(text, encoding="utf-8")
    return out_path
