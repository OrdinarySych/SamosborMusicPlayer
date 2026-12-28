package ru.samosbor.music;

import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.SoundEventListener;
import net.minecraft.client.sounds.WeighedSoundEvents;
import net.minecraft.resources.Identifier;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Listens to nearby note-block sounds and matches them against the player's song library
 * on a dedicated background thread using prebuilt pitch-class indexes and a flat float[]
 * voting buffer (0 ms blocking on the Minecraft render thread).
 */
public final class LiveSongMatcher implements SoundEventListener {
    public static final LiveSongMatcher INSTANCE = new LiveSongMatcher();

    private static final double MAX_DISTANCE_SQ = 28.0 * 28.0;
    private static final long BUFFER_WINDOW_MS = 14_000L;
    private static final long MATCH_WINDOW_MS = 12_000L;
    private static final long SILENCE_CLEAR_MS = 6_000L;
    private static final int MAX_HEARD_NOTES = 24;
    private static final double BUCKET_MS = 80.0;
    private static final long PEAK_MERGE_MS = 2_500L;
    private static final long REFINE_TOLERANCE_MS = 150L;
    private static final long MIN_SUBMIT_INTERVAL_MS = 600L;

    public record HeardNote(long wallMs, int step, String instrument) {
    }

    public record DetectedMatch(
            SongData song,
            SongData.PartData matchedPart,
            long songStartEpochMs,
            double confidence,
            int matchedNotes,
            String heardInstrument
    ) {
        public long livePositionMs(long nowWallMs, int latencyCompMs) {
            long pos = (nowWallMs - songStartEpochMs) + latencyCompMs;
            return Math.max(0L, Math.min(song.durationMs, pos));
        }
    }

    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "SamosborMusic-Matcher");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean inFlight = new AtomicBoolean(false);

    private final Deque<HeardNote> heard = new ArrayDeque<>(MAX_HEARD_NOTES + 4);
    private volatile List<DetectedMatch> matches = List.of();
    private volatile int selectedMatchIndex = 0;
    private volatile int heardCountSnapshot = 0;

    private long lastSubmitWallMs = 0L;
    private long lastHeardWallMs = 0L;
    private long heardSeq = 0L;
    private long lastMatchedSeq = 0L;

    // Reusable scratch buffer owned exclusively by the matcher lock
    private float[] bucketBuffer = new float[8192];

    private LiveSongMatcher() {
    }

    public static int pitchToStep(float pitch) {
        if (!Float.isFinite(pitch) || pitch < 0.45f || pitch > 2.15f) {
            return -1;
        }
        int step = (int) Math.round(12.0 * (Math.log(pitch) / Math.log(2.0)) + 12.0);
        if (step < NoteNames.MIN_STEP || step > NoteNames.MAX_STEP) {
            return -1;
        }
        return step;
    }

    public static String soundPathToInstrument(String path) {
        if (path == null || path.isEmpty()) {
            return null;
        }
        String lower = path.toLowerCase(Locale.ROOT);
        if (!lower.contains("note_block")) {
            return null;
        }
        if (lower.endsWith("guitar")) {
            return "guitar";
        }
        if (lower.endsWith("bass")) {
            return "bass";
        }
        if (lower.endsWith("flute")) {
            return "flute";
        }
        if (lower.endsWith("harp") || lower.endsWith("pling") || lower.endsWith("bit")) {
            return "piano";
        }
        return null;
    }

    @Override
    public void onPlaySound(SoundInstance sound, WeighedSoundEvents soundEvent, float range) {
        if (!MusicConfig.get().autoDetectLive || sound == null) {
            return;
        }
        if (MusicPlaybackEngine.INSTANCE.getState() == MusicPlaybackEngine.State.PLAYING) {
            return;
        }
        Identifier id = sound.getIdentifier();
        if (id == null) {
            return;
        }
        String instrument = soundPathToInstrument(id.getPath());
        if (instrument == null) {
            return;
        }
        int step = pitchToStep(sound.getPitch());
        if (step < 0) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.player != null && !sound.isRelative()) {
            double dx = sound.getX() - mc.player.getX();
            double dy = sound.getY() - mc.player.getY();
            double dz = sound.getZ() - mc.player.getZ();
            if (dx * dx + dy * dy + dz * dz > MAX_DISTANCE_SQ) {
                return;
            }
        }
        recordHeardNote(System.currentTimeMillis(), step, instrument);
    }

    public synchronized void recordHeardNote(long wallMs, int step, String instrument) {
        if (step < NoteNames.MIN_STEP || step > NoteNames.MAX_STEP) {
            return;
        }
        String inst = instrument != null ? instrument : "unknown";
        for (HeardNote n : heard) {
            if (n.step() == step && inst.equals(n.instrument()) && Math.abs(wallMs - n.wallMs()) <= 25L) {
                return;
            }
        }
        heard.addLast(new HeardNote(wallMs, step, inst));
        lastHeardWallMs = wallMs;
        heardSeq++;
        while (heard.size() > MAX_HEARD_NOTES) {
            heard.removeFirst();
        }
        while (!heard.isEmpty() && wallMs - heard.peekFirst().wallMs() > BUFFER_WINDOW_MS) {
            heard.removeFirst();
        }
        heardCountSnapshot = heard.size();
    }

    public synchronized void clear() {
        heard.clear();
        matches = List.of();
        selectedMatchIndex = 0;
        lastHeardWallMs = 0L;
        lastSubmitWallMs = 0L;
        heardCountSnapshot = 0;
        heardSeq = 0L;
        lastMatchedSeq = 0L;
    }

    public void shutdown() {
        worker.shutdownNow();
    }

    /**
     * Non-blocking tick invoked from the Minecraft client thread.
     * Heavy matching work always runs on the background SamosborMusic-Matcher thread.
     */
    public void tick(Minecraft mc) {
        if (mc == null || mc.player == null || !MusicConfig.get().autoDetectLive) {
            if (heardCountSnapshot > 0 || !matches.isEmpty()) {
                clear();
            }
            return;
        }
        if (MusicPlaybackEngine.INSTANCE.getState() == MusicPlaybackEngine.State.PLAYING) {
            return;
        }

        long now = System.currentTimeMillis();
        final List<HeardNote> snapshot;
        final List<SongData> songs;
        final long seq;
        final DetectedMatch previous;

        synchronized (this) {
            if (lastHeardWallMs == 0L || now - lastHeardWallMs > SILENCE_CLEAR_MS) {
                if (!matches.isEmpty() || !heard.isEmpty()) {
                    clear();
                }
                return;
            }
            if (heardSeq == lastMatchedSeq || now - lastSubmitWallMs < MIN_SUBMIT_INTERVAL_MS) {
                return;
            }
            if (!inFlight.compareAndSet(false, true)) {
                return;
            }
            lastSubmitWallMs = now;
            seq = heardSeq;
            snapshot = new ArrayList<>(heard.size());
            for (HeardNote n : heard) {
                if (now - n.wallMs() <= MATCH_WINDOW_MS) {
                    snapshot.add(n);
                }
            }
            previous = getCurrentMatch();
        }

        songs = SongLibrary.getSongs();
        if (snapshot.size() < 5 || songs.isEmpty()) {
            inFlight.set(false);
            return;
        }

        worker.execute(() -> {
            try {
                List<DetectedMatch> found = computeMatches(snapshot, songs, now, previous);
                synchronized (this) {
                    if (lastHeardWallMs > 0L && System.currentTimeMillis() - lastHeardWallMs <= SILENCE_CLEAR_MS) {
                        matches = found;
                        selectedMatchIndex = keepPreviousSelection(found, previous);
                        lastMatchedSeq = Math.max(lastMatchedSeq, seq);
                    }
                }
            } catch (Throwable ignored) {
                // Keep render thread isolated from matcher errors
            } finally {
                inFlight.set(false);
            }
        });
    }

    public List<DetectedMatch> getMatches() {
        return matches;
    }

    public DetectedMatch getCurrentMatch() {
        List<DetectedMatch> snap = matches;
        if (snap.isEmpty()) {
            return null;
        }
        int idx = selectedMatchIndex;
        if (idx < 0 || idx >= snap.size()) {
            idx = 0;
        }
        return snap.get(idx);
    }

    public int getCurrentMatchIndex() {
        return selectedMatchIndex;
    }

    public synchronized DetectedMatch cycleNextMatch() {
        List<DetectedMatch> snap = matches;
        if (snap.isEmpty()) {
            return null;
        }
        selectedMatchIndex = (selectedMatchIndex + 1) % snap.size();
        return snap.get(selectedMatchIndex);
    }

    public int getHeardCount() {
        return heardCountSnapshot;
    }

    /**
     * Synchronous matching entry point (used by tests/benchmarks).
     */
    public synchronized void updateMatches(List<SongData> songs, long nowWallMs) {
        while (!heard.isEmpty() && nowWallMs - heard.peekFirst().wallMs() > BUFFER_WINDOW_MS) {
            heard.removeFirst();
        }
        heardCountSnapshot = heard.size();
        if (lastHeardWallMs == 0L || nowWallMs - lastHeardWallMs > SILENCE_CLEAR_MS || songs == null || songs.isEmpty()) {
            matches = List.of();
            selectedMatchIndex = 0;
            return;
        }
        List<HeardNote> window = new ArrayList<>(heard.size());
        for (HeardNote n : heard) {
            if (nowWallMs - n.wallMs() <= MATCH_WINDOW_MS) {
                window.add(n);
            }
        }
        DetectedMatch previous = getCurrentMatch();
        List<DetectedMatch> found = computeMatches(window, songs, nowWallMs, previous);
        matches = found;
        selectedMatchIndex = keepPreviousSelection(found, previous);
        lastMatchedSeq = heardSeq;
    }

    private int keepPreviousSelection(List<DetectedMatch> found, DetectedMatch previous) {
        if (found.isEmpty() || previous == null) {
            return 0;
        }
        for (int i = 0; i < found.size(); i++) {
            DetectedMatch m = found.get(i);
            if (m.song() == previous.song()
                    && Math.abs(m.songStartEpochMs() - previous.songStartEpochMs()) < 1_500L) {
                return i;
            }
        }
        return 0;
    }

    private List<DetectedMatch> computeMatches(
            List<HeardNote> window,
            List<SongData> songs,
            long nowWallMs,
            DetectedMatch previous
    ) {
        if (window.size() < 5) {
            return List.of();
        }
        long span = window.get(window.size() - 1).wallMs() - window.get(0).wallMs();
        if (span < 1_000L) {
            return List.of();
        }

        Map<String, Integer> instCounts = new HashMap<>(8);
        for (HeardNote n : window) {
            instCounts.merge(n.instrument(), 1, Integer::sum);
        }
        String dominantInst = instCounts.entrySet().stream()
                .max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey)
                .orElse("unknown");

        // Copy window into primitive arrays for zero-boxing tight loop
        int wSize = window.size();
        long[] wWall = new long[wSize];
        int[] wStep = new int[wSize];
        int[] wPc = new int[wSize];
        for (int i = 0; i < wSize; i++) {
            HeardNote hn = window.get(i);
            wWall[i] = hn.wallMs();
            wStep[i] = hn.step();
            wPc[i] = hn.step() % 12;
        }

        List<DetectedMatch> candidates = new ArrayList<>();
        synchronized (this) {
            for (SongData song : songs) {
                if (song == null || song.parts == null) {
                    continue;
                }
                for (SongData.PartData part : song.parts) {
                    if (part == null || part.notes == null || part.notes.size() < 5) {
                        continue;
                    }
                    if (part.pcTimesMs == null || part.pcSteps == null) {
                        part.buildPitchIndex();
                    }
                    matchPartFlat(song, part, wWall, wStep, wPc, dominantInst, nowWallMs, candidates);
                }
            }
        }

        candidates.sort(Comparator
                .comparingDouble(DetectedMatch::confidence).reversed()
                .thenComparingInt(m -> -m.matchedNotes())
                .thenComparing(Comparator.comparingLong(DetectedMatch::songStartEpochMs).reversed()));

        List<DetectedMatch> distinct = new ArrayList<>(4);
        for (DetectedMatch c : candidates) {
            boolean duplicate = false;
            for (DetectedMatch existing : distinct) {
                if (existing.song() == c.song()
                        && Math.abs(existing.songStartEpochMs() - c.songStartEpochMs()) < PEAK_MERGE_MS) {
                    duplicate = true;
                    break;
                }
            }
            if (!duplicate) {
                distinct.add(c);
                if (distinct.size() >= 4) {
                    break;
                }
            }
        }
        return distinct;
    }

    private void matchPartFlat(
            SongData song,
            SongData.PartData part,
            long[] wWall,
            int[] wStep,
            int[] wPc,
            String dominantInst,
            long nowWallMs,
            List<DetectedMatch> outCandidates
    ) {
        long maxElapsed = song.durationMs + 1_500L;
        int numBuckets = (int) Math.ceil(maxElapsed / BUCKET_MS) + 16;
        if (numBuckets > 40_000) {
            return;
        }
        if (bucketBuffer.length < numBuckets) {
            bucketBuffer = new float[Math.max(numBuckets, bucketBuffer.length * 2)];
        }
        float[] buckets = bucketBuffer;
        Arrays.fill(buckets, 0, numBuckets, 0.0f);

        float instBonus = dominantInst.equalsIgnoreCase(part.instrument) ? 1.15f : 1.0f;
        int[][] pcTimes = part.pcTimesMs;
        byte[][] pcSteps = part.pcSteps;

        // Track top bucket threshold lazily
        float maxVote = 0.0f;
        for (int i = 0; i < wWall.length; i++) {
            int pc = wPc[i];
            int[] times = pcTimes[pc];
            byte[] steps = pcSteps[pc];
            if (times.length == 0) {
                continue;
            }
            long hnWall = wWall[i];
            int hnStep = wStep[i];
            long relNow = nowWallMs - hnWall;

            for (int j = 0; j < times.length; j++) {
                long elapsed = relNow + times[j];
                if (elapsed < -500L || elapsed > maxElapsed) {
                    continue;
                }
                int bIdx = (int) Math.round((elapsed + 500.0) / BUCKET_MS);
                if (bIdx < 1 || bIdx >= numBuckets - 1) {
                    continue;
                }
                float w = (steps[j] == hnStep ? 1.0f : 0.55f) * instBonus;
                float center = buckets[bIdx] + w;
                buckets[bIdx] = center;
                buckets[bIdx - 1] += w * 0.35f;
                buckets[bIdx + 1] += w * 0.35f;
                if (center > maxVote) {
                    maxVote = center;
                }
            }
        }

        if (maxVote < 3.5f) {
            return;
        }

        // Extract top 3 distinct origin peaks separated by PEAK_MERGE_MS
        int minGapBuckets = Math.max(1, (int) Math.round(PEAK_MERGE_MS / BUCKET_MS));
        int[] peakBuckets = new int[3];
        float[] peakScores = new float[3];
        int peakCount = 0;

        for (int b = 1; b < numBuckets - 1; b++) {
            float v = buckets[b];
            if (v < 3.5f) {
                continue;
            }
            if (v < buckets[b - 1] || v < buckets[b + 1]) {
                continue;
            }
            // Merge with nearby peak if within minGapBuckets
            int mergedIdx = -1;
            for (int p = 0; p < peakCount; p++) {
                if (Math.abs(peakBuckets[p] - b) < minGapBuckets) {
                    mergedIdx = p;
                    break;
                }
            }
            if (mergedIdx >= 0) {
                if (v > peakScores[mergedIdx]) {
                    peakScores[mergedIdx] = v;
                    peakBuckets[mergedIdx] = b;
                }
                continue;
            }
            if (peakCount < 3) {
                peakBuckets[peakCount] = b;
                peakScores[peakCount] = v;
                peakCount++;
            } else {
                int minPos = 0;
                for (int p = 1; p < 3; p++) {
                    if (peakScores[p] < peakScores[minPos]) {
                        minPos = p;
                    }
                }
                if (v > peakScores[minPos]) {
                    peakBuckets[minPos] = b;
                    peakScores[minPos] = v;
                }
            }
        }

        long[] residuals = new long[wWall.length];
        Set<Integer> distinctSteps = new HashSet<>(16);

        for (int p = 0; p < peakCount; p++) {
            double approxElapsed = peakBuckets[p] * BUCKET_MS - 500.0;
            long approxOrigin = Math.round(nowWallMs - approxElapsed);

            int matched = 0;
            double scoreSum = 0.0;
            distinctSteps.clear();

            for (int i = 0; i < wWall.length; i++) {
                int pc = wPc[i];
                int[] times = pcTimes[pc];
                byte[] steps = pcSteps[pc];
                if (times.length == 0) {
                    continue;
                }
                long hnWall = wWall[i];
                int hnStep = wStep[i];
                long bestAbsDiff = REFINE_TOLERANCE_MS + 1L;
                long bestOrigin = 0L;
                double bestScore = 0.0;

                for (int j = 0; j < times.length; j++) {
                    long candidateOrigin = hnWall - times[j];
                    long diff = Math.abs(candidateOrigin - approxOrigin);
                    if (diff <= REFINE_TOLERANCE_MS) {
                        double sc = steps[j] == hnStep ? 1.0 : 0.65;
                        if (sc > bestScore || (sc == bestScore && diff < bestAbsDiff)) {
                            bestScore = sc;
                            bestAbsDiff = diff;
                            bestOrigin = candidateOrigin;
                        }
                    }
                }
                if (bestScore > 0.0) {
                    residuals[matched++] = bestOrigin;
                    scoreSum += bestScore;
                    distinctSteps.add(hnStep);
                }
            }

            if (matched < 5 || distinctSteps.size() < 2) {
                continue;
            }
            double confidence = Math.min(1.0, (scoreSum / wWall.length) * instBonus);
            if (confidence < 0.45) {
                continue;
            }
            Arrays.sort(residuals, 0, matched);
            long refinedOrigin = residuals[matched / 2];
            outCandidates.add(new DetectedMatch(song, part, refinedOrigin, confidence, matched, dominantInst));
        }
    }
}
