package ru.samosbor.music;

import net.minecraft.world.item.ItemStack;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

public final class NoteNames {
    public static final int NOTE_COUNT = 25;
    public static final int MIN_STEP = 0;
    public static final int MAX_STEP = 24;

    public static final String[] CANONICAL = {
            "F#3", "G3", "G#3", "A3", "A#3", "B3",
            "C4", "C#4", "D4", "D#4", "E4", "F4",
            "F#4", "G4", "G#4", "A4", "A#4", "B4",
            "C5", "C#5", "D5", "D#5", "E5", "F5",
            "F#5"
    };

    private static final Map<String, Integer> NAME_TO_STEP = new HashMap<>();

    static {
        for (int i = 0; i < CANONICAL.length; i++) {
            NAME_TO_STEP.put(CANONICAL[i].toUpperCase(Locale.ROOT), i);
        }
        // Flat enharmonic aliases
        NAME_TO_STEP.put("GB3", 0);
        NAME_TO_STEP.put("AB3", 2);
        NAME_TO_STEP.put("BB3", 4);
        NAME_TO_STEP.put("DB4", 7);
        NAME_TO_STEP.put("EB4", 9);
        NAME_TO_STEP.put("GB4", 12);
        NAME_TO_STEP.put("AB4", 14);
        NAME_TO_STEP.put("BB4", 16);
        NAME_TO_STEP.put("DB5", 19);
        NAME_TO_STEP.put("EB5", 21);
        NAME_TO_STEP.put("GB5", 24);
    }

    private NoteNames() {
    }

    public static String stepName(int step) {
        if (step < MIN_STEP || step > MAX_STEP) {
            return "?";
        }
        return CANONICAL[step];
    }

    public static int normalizeNoteName(String raw) {
        if (raw == null || raw.isBlank()) {
            return -1;
        }
        String s = raw.trim()
                .replace('♯', '#')
                .replace('♭', 'b')
                .replace(" ", "")
                .replace("_", "")
                .replace("-", "")
                .toUpperCase(Locale.ROOT);
        Integer exact = NAME_TO_STEP.get(s);
        if (exact != null) {
            return exact;
        }
        // Handle formats like "NOTE_F#3", "KEY.G#4", "ARIKEYS:NOTE_C4", etc.
        String stripped = s;
        int colon = stripped.lastIndexOf(':');
        if (colon >= 0) {
            stripped = stripped.substring(colon + 1);
        }
        int dot = stripped.lastIndexOf('.');
        if (dot >= 0) {
            stripped = stripped.substring(dot + 1);
        }
        if (stripped.startsWith("NOTE")) {
            stripped = stripped.substring(4);
        }
        stripped = stripped.replace("SHARP", "#").replace("FLAT", "B");
        exact = NAME_TO_STEP.get(stripped);
        if (exact != null) {
            return exact;
        }
        // Match trailing note token inside longer labels like "Нота F#4"
        for (int len = 3; len >= 2; len--) {
            if (stripped.length() >= len) {
                String tail = stripped.substring(stripped.length() - len);
                Integer found = NAME_TO_STEP.get(tail);
                if (found != null) {
                    return found;
                }
            }
        }
        return -1;
    }

    public static int foldToRange(int step) {
        int s = step;
        while (s < MIN_STEP) {
            s += 12;
        }
        while (s > MAX_STEP) {
            s -= 12;
        }
        return s;
    }

    public static int transposeAndFold(int step, int transposeSemitones) {
        return foldToRange(step + transposeSemitones);
    }

    public static String detectInstrument(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return null;
        }
        return detectInstrumentByName(stack.getHoverName().getString());
    }

    public static String detectInstrumentByName(String displayName) {
        if (displayName == null || displayName.isBlank()) {
            return null;
        }
        String lower = displayName.toLowerCase(Locale.ROOT);
        if (lower.contains("бас") || lower.contains("bass") || lower.contains("tiner")) {
            return "bass";
        }
        if (lower.contains("гитар") || lower.contains("guitar") || lower.contains("елисей")) {
            return "guitar";
        }
        if (lower.contains("флейт") || lower.contains("flute") || lower.contains("фальшь")) {
            return "flute";
        }
        if (lower.contains("пианин") || lower.contains("рояль") || lower.contains("piano") || lower.contains("synth")) {
            return "piano";
        }
        return null;
    }

    public static String instrumentLabelRu(String id) {
        if (id == null) {
            return "Не выбран";
        }
        return switch (id) {
            case "bass" -> "Бас-гитара";
            case "guitar" -> "Гитара";
            case "flute" -> "Флейта";
            case "piano" -> "Пианино";
            case "solo" -> "Соло";
            default -> id;
        };
    }

    public static int baseMidiForInstrument(String id) {
        if (id == null) {
            return 42;
        }
        return switch (id) {
            case "bass" -> 30;
            case "guitar" -> 42;
            case "piano" -> 54;
            case "flute" -> 66;
            default -> 42;
        };
    }
}
