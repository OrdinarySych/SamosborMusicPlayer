import ru.samosbor.music.DirectMidiLoader;
import ru.samosbor.music.LiveSongMatcher;
import ru.samosbor.music.MusicPlaybackEngine;
import ru.samosbor.music.NoteNames;
import ru.samosbor.music.SongData;
import ru.samosbor.music.SongLibrary;
import ru.samosbor.music.SyncCode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

public final class VerifyMusicMod {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAILED: " + msg);
        }
        passed++;
    }

    public static void main(String[] args) throws Exception {
        // 1. All 25 AriKeys note names F#3..F#5
        for (int i = 0; i < NoteNames.CANONICAL.length; i++) {
            String name = NoteNames.CANONICAL[i];
            check(NoteNames.normalizeNoteName(name) == i, "canonical " + name + " -> " + i);
            check(NoteNames.normalizeNoteName(name.toLowerCase()) == i, "lowercase " + name);
            check(NoteNames.normalizeNoteName("arikeys:note_" + name) == i, "prefixed " + name);
        }
        check(NoteNames.normalizeNoteName("F♯4") == 12, "unicode sharp F♯4");
        check(NoteNames.normalizeNoteName("Bb3") == 4, "flat Bb3");
        check(NoteNames.normalizeNoteName("invalid") == -1, "invalid note");

        // 2. Transpose octave folding always lands in 0..24
        for (int step = 0; step <= 24; step++) {
            for (int tr = -24; tr <= 24; tr++) {
                int folded = NoteNames.transposeAndFold(step, tr);
                check(folded >= 0 && folded <= 24, "fold(" + step + ", " + tr + ") = " + folded);
                check(((folded - (step + tr)) % 12 + 12) % 12 == 0, "pitch class preserved for " + step + "+" + tr);
            }
        }

        // 3. Instrument detection
        check("guitar".equals(NoteNames.detectInstrumentByName("Гитара 'Елисей'")), "guitar ru");
        check("bass".equals(NoteNames.detectInstrumentByName("Бас-гитара 'Tiner'")), "bass ru");
        check("flute".equals(NoteNames.detectInstrumentByName("Флейта 'фальшь'")), "flute ru");
        check("piano".equals(NoteNames.detectInstrumentByName("Пианино")), "piano ru");
        check(NoteNames.detectInstrumentByName("Лопата") == null, "non-instrument");

        // 4. UTC clock sync calculation
        long now = 1_700_000_003_200L;
        long target = MusicPlaybackEngine.computeClockSyncTargetEpochMs(now, 5);
        check(target % 5000L == 0L, "target aligned to 5s boundary");
        check(target - now >= 1500L, "lead time >= 1500ms");
        check(target == 1_700_000_005_000L, "exact 5s target got " + target);

        long near = 1_700_000_004_000L;
        long target2 = MusicPlaybackEngine.computeClockSyncTargetEpochMs(near, 5);
        check(target2 == 1_700_000_010_000L, "skips too-close boundary got " + target2);

        // 4b. Drift-free monotonic anchor clock survives 500ms lag spike
        long anchorNano = 1_000_000_000L;
        double posAfterLag = MusicPlaybackEngine.computeAnchoredPosMs(10_000.0, anchorNano, anchorNano + 500_000_000L, 1.0);
        check(Math.abs(posAfterLag - 10_500.0) < 0.001, "anchored clock 1.0x after 500ms lag got " + posAfterLag);
        double posFast = MusicPlaybackEngine.computeAnchoredPosMs(10_000.0, anchorNano, anchorNano + 400_000_000L, 1.25);
        check(Math.abs(posFast - 10_500.0) < 0.001, "anchored clock 1.25x got " + posFast);

        // 4c. Auto-switch part gating & pause/re-equip protection
        check(!MusicPlaybackEngine.shouldAutoSwitchPart(false, MusicPlaybackEngine.State.STOPPED, "guitar", "bass"),
                "autoSwitch disabled prevents switch");
        check(!MusicPlaybackEngine.shouldAutoSwitchPart(true, MusicPlaybackEngine.State.PAUSED, "guitar", "bass"),
                "paused playback never auto-switches");
        check(!MusicPlaybackEngine.shouldAutoSwitchPart(true, MusicPlaybackEngine.State.PLAYING, "guitar", "bass"),
                "playing playback never auto-switches");
        check(!MusicPlaybackEngine.shouldAutoSwitchPart(true, MusicPlaybackEngine.State.STOPPED, "guitar", "guitar"),
                "re-equipping same instrument never auto-switches");
        check(!MusicPlaybackEngine.shouldAutoSwitchPart(true, MusicPlaybackEngine.State.STOPPED, null, "guitar"),
                "empty hand never auto-switches");
        check(MusicPlaybackEngine.shouldAutoSwitchPart(true, MusicPlaybackEngine.State.STOPPED, "bass", "guitar"),
                "instrument swap while stopped auto-switches");

        SongData synthSong = new SongData();
        synthSong.parts.add(new SongData.PartData("guitar", "Гитара", "guitar", 42,
                List.of(new SongData.NoteEvent(0, 0, 100))));
        synthSong.parts.add(new SongData.PartData("solo", "Соло", "guitar", 42,
                List.of(new SongData.NoteEvent(0, 12, 100))));
        check("solo".equals(MusicPlaybackEngine.pickPartForSong(synthSong, "guitar", "solo", false).id),
                "autoSwitch off keeps preferred solo part");
        check("guitar".equals(MusicPlaybackEngine.pickPartForSong(synthSong, "guitar", "solo", true).id),
                "autoSwitch on picks held instrument part");
        check("solo".equals(MusicPlaybackEngine.pickPartForSong(synthSong, "guitar", null, false).id),
                "autoSwitch off without preferred falls back to solo");

        // 5. Direct MIDI loading on user's real MIDI file
        Path midiPath = Path.of("C:\\Users\\Sych\\Downloads\\Everlasting Summer - Blow with The Fires [MIDIfind.com].mid");
        if (Files.isRegularFile(midiPath)) {
            SongData midiSong = DirectMidiLoader.load(midiPath);
            check(!midiSong.parts.isEmpty(), "MIDI song has parts");
            check(midiSong.durationMs > 10_000L, "MIDI song duration > 10s: " + midiSong.durationMs);
            int totalNotes = 0;
            for (SongData.PartData p : midiSong.parts) {
                check(!p.notes.isEmpty(), "MIDI part " + p.id + " non-empty");
                for (SongData.NoteEvent ev : p.notes) {
                    check(ev.n >= 0 && ev.n <= 24, "MIDI note in range: " + ev.n);
                    totalNotes++;
                }
            }
            System.out.println("DirectMidiLoader OK: '" + midiSong.title + "', bpm=" + midiSong.bpm
                    + ", dur=" + SongData.formatTime(midiSong.durationMs)
                    + ", parts=" + midiSong.parts.size() + ", totalNotes=" + totalNotes);
        }

        // 6. LiveSongMatcher.pitchToStep across all 25 vanilla pitches
        for (int step = 0; step <= 24; step++) {
            float pitch = (float) Math.pow(2.0, (step - 12.0) / 12.0);
            check(LiveSongMatcher.pitchToStep(pitch) == step, "pitchToStep(" + pitch + ") == " + step);
        }
        check(LiveSongMatcher.pitchToStep(0.2f) == -1, "pitch too low rejected");
        check(LiveSongMatcher.pitchToStep(3.0f) == -1, "pitch too high rejected");
        check("guitar".equals(LiveSongMatcher.soundPathToInstrument("block.note_block.guitar")), "guitar sound");
        check("bass".equals(LiveSongMatcher.soundPathToInstrument("block.note_block.bass")), "bass sound");
        check("flute".equals(LiveSongMatcher.soundPathToInstrument("block.note_block.flute")), "flute sound");
        check("piano".equals(LiveSongMatcher.soundPathToInstrument("block.note_block.harp")), "harp sound -> piano");
        check(LiveSongMatcher.soundPathToInstrument("block.stone.break") == null, "non-note sound ignored");

        // 7. Optional: verify every JSON in directory passed as arg[0] + LiveSongMatcher + SyncCode
        if (args.length > 0) {
            Path dir = Path.of(args[0]);
            check(Files.isDirectory(dir), "JSON dir exists: " + dir);
            List<SongData> loadedSongs = new ArrayList<>();
            try (Stream<Path> stream = Files.list(dir)) {
                for (Path p : stream.toList()) {
                    if (p.getFileName().toString().toLowerCase().endsWith(".json")) {
                        SongData s = SongLibrary.loadJson(p);
                        check(s.version == 1, "version==1 for " + p.getFileName());
                        check(!s.parts.isEmpty(), "parts non-empty for " + p.getFileName());
                        check(s.durationMs > 5000L, "duration>5s for " + p.getFileName());
                        StringBuilder summary = new StringBuilder();
                        for (SongData.PartData part : s.parts) {
                            check(!part.notes.isEmpty(), "part " + part.id + " non-empty");
                            check(part.pcTimesMs != null && part.pcTimesMs.length == 12, "pcTimesMs built for " + part.id);
                            check(part.pcSteps != null && part.pcSteps.length == 12, "pcSteps built for " + part.id);
                            int indexed = 0;
                            for (int pc = 0; pc < 12; pc++) {
                                check(part.pcTimesMs[pc].length == part.pcSteps[pc].length, "pc array len match");
                                indexed += part.pcTimesMs[pc].length;
                            }
                            check(indexed == part.notes.size(), "indexed count matches notes for " + part.id);
                            for (SongData.NoteEvent ev : part.notes) {
                                check(ev.n >= 0 && ev.n <= 24, "note in 0..24: " + ev.n);
                                check(ev.t >= 0 && ev.d > 0, "valid timing");
                            }
                            summary.append(part.id).append("=").append(part.notes.size()).append(" ");
                        }
                        System.out.println("JSON OK: " + p.getFileName() + " | '" + s.title + "' | "
                                + SongData.formatTime(s.durationMs) + " | " + summary.toString().trim());
                        loadedSongs.add(s);
                    }
                }
            }
            check(!loadedSongs.isEmpty(), "at least 1 JSON verified");

            // Test SyncCode encode -> parse (with Discord wrapper text) -> live pos -> lookup
            SongData sample = loadedSongs.get(0);
            String code = SyncCode.encode(sample, 45_000L, 1_700_000_000_000L, 1.25, -2);
            SyncCode.ParsedCode parsed = SyncCode.parse("Го со мной! " + code + " заходи!");
            check(parsed != null, "SyncCode parsed from Discord message");
            check(parsed.songHash().equals(SyncCode.songHash(sample)), "SyncCode hash matches");
            check(parsed.posMs() == 45_000L, "SyncCode posMs");
            check(Math.abs(parsed.speed() - 1.25) < 0.001, "SyncCode speed 1.25x");
            check(parsed.transpose() == -2, "SyncCode transpose -2");
            long livePos = SyncCode.computeLivePosMs(parsed, 1_700_000_004_000L, 60);
            check(livePos == 50_060L, "SyncCode livePos at 1.25x + 60ms latency got " + livePos);
            check(SyncCode.findMatchingSong(loadedSongs, parsed.songHash()) == sample, "SyncCode finds song");
            System.out.println("SyncCode OK: " + code + " -> livePos=" + livePos + "ms");

            // Test LiveSongMatcher mid-song recognition on Nirvana (or first song)
            SongData targetSong = loadedSongs.stream()
                    .filter(s -> s.title.toLowerCase().contains("nirvana"))
                    .findFirst()
                    .orElse(loadedSongs.get(0));
            SongData.PartData targetPart = targetSong.findPart("guitar");
            if (targetPart == null) {
                targetPart = targetSong.parts.get(0);
            }
            long fakeStartEpoch = 1_700_000_100_000L;
            long sliceFromMs = 65_000L;
            List<SongData.NoteEvent> slice = new ArrayList<>();
            for (SongData.NoteEvent ev : targetPart.notes) {
                if (ev.t >= sliceFromMs && slice.size() < 12) {
                    slice.add(ev);
                }
            }
            check(slice.size() >= 8, "enough slice notes for LiveSongMatcher test");
            LiveSongMatcher.INSTANCE.clear();
            long[] jitter = {10, -18, 22, -12, 15, -24, 8, -10, 20, -15, 12, -8};
            long lastWall = 0L;
            for (int i = 0; i < slice.size(); i++) {
                SongData.NoteEvent ev = slice.get(i);
                int step = (i == 4) ? ((ev.n + 3) % 25) : ev.n; // Inject 1 corrupted note
                long wall = fakeStartEpoch + ev.t + jitter[i % jitter.length];
                LiveSongMatcher.INSTANCE.recordHeardNote(wall, step, targetPart.instrument);
                lastWall = wall;
            }
            long testNow = lastWall + 200L;
            // Warm up JIT, then benchmark single flat-array pass across all songs
            for (int w = 0; w < 3; w++) {
                LiveSongMatcher.INSTANCE.updateMatches(loadedSongs, testNow);
            }
            long t0 = System.nanoTime();
            LiveSongMatcher.INSTANCE.updateMatches(loadedSongs, testNow);
            double elapsedMs = (System.nanoTime() - t0) / 1_000_000.0;
            LiveSongMatcher.DetectedMatch top = LiveSongMatcher.INSTANCE.getCurrentMatch();
            check(top != null, "LiveSongMatcher found match");
            check(top.song() == targetSong, "LiveSongMatcher matched expected song, got " + (top != null ? top.song().title : "null"));
            long expectedPos = testNow - fakeStartEpoch;
            long detectedPos = top.livePositionMs(testNow, 0);
            long errMs = Math.abs(detectedPos - expectedPos);
            check(errMs <= 50L, "LiveSongMatcher timing error <= 50ms, got " + errMs + "ms (matches=" + LiveSongMatcher.INSTANCE.getMatches().size() + ")");
            check(elapsedMs < 60.0, "LiveSongMatcher pass too slow: " + elapsedMs + "ms");
            System.out.println("LiveSongMatcher OK: '" + top.song().title + "' part=" + top.matchedPart().id
                    + " conf=" + String.format("%.2f", top.confidence())
                    + " matched=" + top.matchedNotes() + "/" + slice.size()
                    + " err=" + errMs + "ms, passTime=" + String.format("%.2f", elapsedMs) + "ms"
                    + " (songs=" + loadedSongs.size() + ", total peaks=" + LiveSongMatcher.INSTANCE.getMatches().size() + ")");
        }

        System.out.println("ALL CHECKS PASSED (" + passed + " assertions)");
    }
}
