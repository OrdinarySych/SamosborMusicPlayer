package ru.samosbor.music;

import javax.sound.midi.MetaMessage;
import javax.sound.midi.MidiEvent;
import javax.sound.midi.MidiMessage;
import javax.sound.midi.MidiSystem;
import javax.sound.midi.Sequence;
import javax.sound.midi.ShortMessage;
import javax.sound.midi.Track;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Fallback direct .mid/.midi loader using Java's built-in javax.sound.midi API.
 * Used when a user drops a raw MIDI file into the songs folder or game window.
 */
public final class DirectMidiLoader {
    private static final int NOTE_ON = ShortMessage.NOTE_ON;
    private static final int NOTE_OFF = ShortMessage.NOTE_OFF;
    private static final int PROGRAM_CHANGE = ShortMessage.PROGRAM_CHANGE;
    private static final int SET_TEMPO = 0x51;
    private static final int TRACK_NAME = 0x03;

    private DirectMidiLoader() {
    }

    private record TempoPoint(long tick, double usPerQuarter, double msAtTick) {
    }

    private record RawNote(long startMs, long endMs, int midiNote, int velocity) {
    }

    private static final class TrackNotes {
        String name = "";
        int program = 0;
        final List<RawNote> notes = new ArrayList<>();
    }

    public static SongData load(Path file) throws Exception {
        Sequence seq = MidiSystem.getSequence(file.toFile());
        if (seq.getDivisionType() != Sequence.PPQ) {
            throw new IllegalArgumentException("Unsupported SMPTE MIDI timing in " + file.getFileName());
        }
        int ppq = seq.getResolution();
        List<TempoPoint> tempoMap = buildTempoMap(seq, ppq);
        double firstBpm = tempoMap.isEmpty() ? 120.0 : (60_000_000.0 / tempoMap.get(0).usPerQuarter());

        List<TrackNotes> extracted = new ArrayList<>();
        for (Track track : seq.getTracks()) {
            TrackNotes tn = parseTrack(track, tempoMap, ppq);
            if (!tn.notes.isEmpty()) {
                extracted.add(tn);
            }
        }

        if (extracted.isEmpty()) {
            throw new IllegalArgumentException("No playable non-drum notes found in " + file.getFileName());
        }

        Map<String, List<RawNote>> grouped = new HashMap<>();
        grouped.put("bass", new ArrayList<>());
        grouped.put("guitar", new ArrayList<>());
        grouped.put("piano", new ArrayList<>());
        grouped.put("flute", new ArrayList<>());
        List<RawNote> allNotes = new ArrayList<>();

        for (TrackNotes tn : extracted) {
            String bucket = classifyTrack(tn);
            grouped.get(bucket).addAll(tn.notes);
            allNotes.addAll(tn.notes);
        }

        String rawName = file.getFileName().toString();
        int dot = rawName.lastIndexOf('.');
        String title = dot > 0 ? rawName.substring(0, dot) : rawName;

        SongData song = new SongData();
        song.version = 1;
        song.title = title;
        song.source = "midi";
        song.bpm = Math.round(firstBpm * 10.0) / 10.0;
        song.filePath = file;
        song.fileName = rawName;

        String[] order = {"guitar", "bass", "flute", "piano"};
        for (String inst : order) {
            List<RawNote> raw = grouped.get(inst);
            if (raw == null || raw.isEmpty()) {
                continue;
            }
            int baseMidi = NoteNames.baseMidiForInstrument(inst);
            List<SongData.NoteEvent> converted = convertNotes(raw, baseMidi, inst.equals("bass") ? 2 : 4);
            if (!converted.isEmpty()) {
                song.parts.add(new SongData.PartData(inst, NoteNames.instrumentLabelRu(inst), inst, baseMidi, converted));
            }
        }

        // Always offer a combined solo part
        List<SongData.NoteEvent> solo = convertNotes(allNotes, NoteNames.baseMidiForInstrument("guitar"), 4);
        if (!solo.isEmpty()) {
            song.parts.add(new SongData.PartData("solo", "Соло (все)", "guitar", NoteNames.baseMidiForInstrument("guitar"), solo));
        }

        song.normalize();
        return song;
    }

    private static List<TempoPoint> buildTempoMap(Sequence seq, int ppq) {
        List<long[]> rawTempos = new ArrayList<>();
        for (Track track : seq.getTracks()) {
            for (int i = 0; i < track.size(); i++) {
                MidiEvent ev = track.get(i);
                MidiMessage msg = ev.getMessage();
                if (msg instanceof MetaMessage meta && meta.getType() == SET_TEMPO) {
                    byte[] data = meta.getData();
                    if (data.length >= 3) {
                        int us = ((data[0] & 0xFF) << 16) | ((data[1] & 0xFF) << 8) | (data[2] & 0xFF);
                        rawTempos.add(new long[]{ev.getTick(), us});
                    }
                }
            }
        }
        rawTempos.sort(Comparator.comparingLong(a -> a[0]));

        List<TempoPoint> map = new ArrayList<>();
        double curTick = 0.0;
        double curMs = 0.0;
        double curUs = 500_000.0; // 120 BPM default
        map.add(new TempoPoint(0L, curUs, 0.0));

        for (long[] entry : rawTempos) {
            long tick = entry[0];
            double us = entry[1];
            if (tick > curTick) {
                curMs += ((tick - curTick) * curUs) / (ppq * 1000.0);
                curTick = tick;
            }
            curUs = us;
            if (map.get(map.size() - 1).tick() == tick) {
                map.set(map.size() - 1, new TempoPoint(tick, curUs, curMs));
            } else {
                map.add(new TempoPoint(tick, curUs, curMs));
            }
        }
        return map;
    }

    private static long tickToMs(long tick, List<TempoPoint> tempoMap, int ppq) {
        TempoPoint last = tempoMap.get(0);
        for (int i = 1; i < tempoMap.size(); i++) {
            TempoPoint tp = tempoMap.get(i);
            if (tp.tick() > tick) {
                break;
            }
            last = tp;
        }
        double ms = last.msAtTick() + ((tick - last.tick()) * last.usPerQuarter()) / (ppq * 1000.0);
        return Math.max(0L, Math.round(ms));
    }

    private static TrackNotes parseTrack(Track track, List<TempoPoint> tempoMap, int ppq) {
        TrackNotes tn = new TrackNotes();
        Map<Integer, long[]> active = new HashMap<>();

        for (int i = 0; i < track.size(); i++) {
            MidiEvent ev = track.get(i);
            MidiMessage msg = ev.getMessage();
            long ms = tickToMs(ev.getTick(), tempoMap, ppq);

            if (msg instanceof MetaMessage meta && meta.getType() == TRACK_NAME && tn.name.isEmpty()) {
                tn.name = new String(meta.getData()).trim();
            } else if (msg instanceof ShortMessage sm) {
                int ch = sm.getChannel();
                if (ch == 9) {
                    continue; // Skip percussion channel
                }
                int cmd = sm.getCommand();
                if (cmd == PROGRAM_CHANGE) {
                    tn.program = sm.getData1();
                } else if (cmd == NOTE_ON || cmd == NOTE_OFF) {
                    int pitch = sm.getData1();
                    int vel = sm.getData2();
                    int key = (ch << 8) | pitch;
                    if (cmd == NOTE_ON && vel > 0) {
                        long[] prev = active.put(key, new long[]{ms, vel});
                        if (prev != null && ms - prev[0] >= 25) {
                            tn.notes.add(new RawNote(prev[0], ms, pitch, (int) prev[1]));
                        }
                    } else {
                        long[] started = active.remove(key);
                        if (started != null) {
                            long dur = Math.max(45L, ms - started[0]);
                            tn.notes.add(new RawNote(started[0], started[0] + dur, pitch, (int) started[1]));
                        }
                    }
                }
            }
        }
        return tn;
    }

    private static String classifyTrack(TrackNotes tn) {
        String lower = tn.name.toLowerCase(Locale.ROOT);
        int prog = tn.program;
        double avg = 0.0;
        for (RawNote n : tn.notes) {
            avg += n.midiNote();
        }
        avg /= tn.notes.size();

        if (lower.contains("bass") || lower.contains("бас") || (prog >= 32 && prog <= 39) || avg < 48.0) {
            return "bass";
        }
        if (lower.contains("flute") || lower.contains("vocal") || lower.contains("lead") || lower.contains("melody")
                || lower.contains("флейт") || lower.contains("вокал") || (prog >= 64 && prog <= 79) || avg >= 70.0) {
            return "flute";
        }
        if (lower.contains("piano") || lower.contains("keys") || lower.contains("synth") || lower.contains("organ")
                || lower.contains("пианин") || (prog >= 0 && prog <= 23)) {
            return "piano";
        }
        return "guitar";
    }

    private static List<SongData.NoteEvent> convertNotes(List<RawNote> raw, int baseMidi, int maxPolyphony) {
        List<RawNote> sorted = new ArrayList<>(raw);
        sorted.sort(Comparator.comparingLong(RawNote::startMs).thenComparingInt((RawNote n) -> -n.midiNote()));

        List<SongData.NoteEvent> out = new ArrayList<>();
        int i = 0;
        while (i < sorted.size()) {
            long groupStart = sorted.get(i).startMs();
            List<RawNote> group = new ArrayList<>();
            while (i < sorted.size() && sorted.get(i).startMs() - groupStart <= 18L) {
                group.add(sorted.get(i));
                i++;
            }
            group.sort(Comparator.comparingInt((RawNote n) -> -n.velocity()).thenComparingInt(n -> -n.midiNote()));

            Set<Integer> usedSteps = new HashSet<>();
            for (RawNote n : group) {
                if (usedSteps.size() >= maxPolyphony) {
                    break;
                }
                int step = NoteNames.foldToRange(n.midiNote() - baseMidi);
                if (usedSteps.add(step)) {
                    long dur = Math.max(45L, Math.min(2500L, n.endMs() - n.startMs()));
                    out.add(new SongData.NoteEvent(groupStart, step, dur));
                }
            }
        }
        out.sort(Comparator.comparingLong((SongData.NoteEvent e) -> e.t).thenComparingInt(e -> e.n));
        return out;
    }
}
