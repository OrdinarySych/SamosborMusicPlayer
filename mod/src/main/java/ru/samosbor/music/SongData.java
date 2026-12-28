package ru.samosbor.music;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

public final class SongData {
    public int version = 1;
    public String title;
    public String source;
    public double bpm = 120.0;
    public long durationMs;
    public List<PartData> parts = new ArrayList<>();

    public transient Path filePath;
    public transient String fileName;

    public SongData() {
    }

    public PartData findPart(String partId) {
        if (parts == null || parts.isEmpty()) {
            return null;
        }
        if (partId != null && !partId.isBlank()) {
            for (PartData p : parts) {
                if (partId.equalsIgnoreCase(p.id)) {
                    return p;
                }
            }
        }
        return null;
    }

    public PartData findBestPartForInstrument(String instrumentId) {
        if (parts == null || parts.isEmpty()) {
            return null;
        }
        if (instrumentId != null && !instrumentId.isBlank()) {
            for (PartData p : parts) {
                if (instrumentId.equalsIgnoreCase(p.instrument) || instrumentId.equalsIgnoreCase(p.id)) {
                    return p;
                }
            }
        }
        for (PartData p : parts) {
            if ("solo".equalsIgnoreCase(p.id)) {
                return p;
            }
        }
        return parts.get(0);
    }

    public void normalize() {
        if (title == null || title.isBlank()) {
            title = fileName != null ? fileName : "Без названия";
        }
        if (source == null || source.isBlank()) {
            source = "json";
        }
        if (parts == null) {
            parts = new ArrayList<>();
        }
        long maxEnd = 0L;
        for (PartData p : parts) {
            if (p.id == null || p.id.isBlank()) {
                p.id = p.instrument != null && !p.instrument.isBlank() ? p.instrument : "solo";
            }
            if (p.instrument == null || p.instrument.isBlank()) {
                p.instrument = NoteNames.detectInstrumentByName(p.id);
                if (p.instrument == null) {
                    p.instrument = "guitar";
                }
            }
            if (p.name == null || p.name.isBlank()) {
                p.name = NoteNames.instrumentLabelRu(p.id);
            }
            if (p.baseMidi <= 0) {
                p.baseMidi = NoteNames.baseMidiForInstrument(p.instrument);
            }
            if (p.notes == null) {
                p.notes = new ArrayList<>();
            } else {
                p.notes.removeIf(ev -> ev == null || ev.t < 0 || ev.n < NoteNames.MIN_STEP || ev.n > NoteNames.MAX_STEP);
                p.notes.sort(Comparator.comparingLong((NoteEvent e) -> e.t).thenComparingInt(e -> e.n));
                for (NoteEvent ev : p.notes) {
                    if (ev.d <= 0) {
                        ev.d = 120;
                    }
                    long end = ev.t + ev.d;
                    if (end > maxEnd) {
                        maxEnd = end;
                    }
                }
            }
        }
        parts.removeIf(p -> p.notes == null || p.notes.isEmpty());
        for (PartData p : parts) {
            p.buildPitchIndex();
        }
        if (durationMs <= 0L) {
            durationMs = maxEnd;
        }
    }

    public static String formatTime(long ms) {
        long clamped = Math.max(0L, ms);
        long totalSec = clamped / 1000L;
        long min = totalSec / 60L;
        long sec = totalSec % 60L;
        return String.format("%d:%02d", min, sec);
    }

    public static final class PartData {
        public String id;
        public String name;
        public String instrument;
        public int baseMidi;
        public List<NoteEvent> notes = new ArrayList<>();

        public transient int[][] pcTimesMs;
        public transient byte[][] pcSteps;

        public PartData() {
        }

        public PartData(String id, String name, String instrument, int baseMidi, List<NoteEvent> notes) {
            this.id = id;
            this.name = name;
            this.instrument = instrument;
            this.baseMidi = baseMidi;
            this.notes = notes;
        }

        public void buildPitchIndex() {
            int[] counts = new int[12];
            if (notes != null) {
                for (NoteEvent ev : notes) {
                    if (ev != null && ev.n >= NoteNames.MIN_STEP && ev.n <= NoteNames.MAX_STEP) {
                        counts[ev.n % 12]++;
                    }
                }
            }
            int[][] times = new int[12][];
            byte[][] steps = new byte[12][];
            int[] cursor = new int[12];
            for (int pc = 0; pc < 12; pc++) {
                times[pc] = new int[counts[pc]];
                steps[pc] = new byte[counts[pc]];
            }
            if (notes != null) {
                for (NoteEvent ev : notes) {
                    if (ev != null && ev.n >= NoteNames.MIN_STEP && ev.n <= NoteNames.MAX_STEP) {
                        int pc = ev.n % 12;
                        int idx = cursor[pc]++;
                        times[pc][idx] = (int) Math.min(Integer.MAX_VALUE, ev.t);
                        steps[pc][idx] = (byte) ev.n;
                    }
                }
            }
            this.pcTimesMs = times;
            this.pcSteps = steps;
        }
    }

    public static final class NoteEvent {
        public long t;
        public int n;
        public long d;

        public NoteEvent() {
        }

        public NoteEvent(long t, int n, long d) {
            this.t = t;
            this.n = n;
            this.d = d;
        }
    }
}
