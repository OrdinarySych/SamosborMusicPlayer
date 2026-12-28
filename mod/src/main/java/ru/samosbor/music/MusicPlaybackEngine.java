package ru.samosbor.music;

import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public final class MusicPlaybackEngine {
    private static final Logger LOGGER = LoggerFactory.getLogger(SamosborMusicMod.MOD_ID);
    private static final long STALE_NOTE_SKIP_MS = 250L;

    public enum State {
        STOPPED,
        PLAYING,
        PAUSED,
        COUNTDOWN_CLOCK,
        WAITING_CHAT_CUE,
        COUNTDOWN_CUE
    }

    private record PreparedNote(long t, int step, long d) {
    }

    private record DelayedPress(int step, long dueWallMs, long holdMs) {
    }

    public static final MusicPlaybackEngine INSTANCE = new MusicPlaybackEngine();

    private final ScheduledExecutorService scheduler;

    // Volatile lock-free snapshots for HUD and zero-allocation idle fast path
    private volatile State vState = State.STOPPED;
    private volatile long vPosMs = 0L;
    private volatile long vDurMs = 0L;
    private volatile String vTitle = "";
    private volatile String vPartName = "";
    private volatile String vLastNote = "";
    private volatile long vLastNoteWallMs = 0L;
    private volatile long vTargetEpochMs = 0L;
    private volatile String vStatusMessage = "";
    private volatile long vStatusUntilMs = 0L;
    private volatile boolean vHasActiveReleases = false;

    // Synchronized mutable playback state
    private SongData currentSong;
    private SongData.PartData currentPart;
    private List<PreparedNote> preparedNotes = List.of();
    private int nextNoteIndex = 0;

    // Drift-free monotonic anchor clock
    private double anchorSongPosMs = 0.0;
    private long anchorNano = 0L;
    private double songPosMs = 0.0;

    private int lastCountdownSec = -1;
    private long lastMissingInstrumentWarnMs = 0L;
    private String lastHeldInstrument = null;

    private final Map<Integer, Long> activeReleaseWallMs = new HashMap<>();
    private final List<DelayedPress> delayedPresses = new ArrayList<>();

    private MusicPlaybackEngine() {
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "SamosborMusic-Scheduler");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleAtFixedRate(this::pollSafe, 10, 5, TimeUnit.MILLISECONDS);
    }

    public static long computeClockSyncTargetEpochMs(long nowEpochMs, int intervalSec) {
        long intervalMs = Math.max(1, intervalSec) * 1000L;
        long minStart = nowEpochMs + 1500L;
        return ((minStart + intervalMs - 1L) / intervalMs) * intervalMs;
    }

    /**
     * Drift-free monotonic position calculation relative to an anchor timestamp.
     * Even if a client frame freezes for 500 ms, playback stays locked to real elapsed time.
     */
    public static double computeAnchoredPosMs(double anchorPosMs, long anchorNano, long nowNano, double speed) {
        double elapsedMs = Math.max(0.0, (nowNano - anchorNano) / 1_000_000.0);
        return anchorPosMs + elapsedMs * speed;
    }

    public static boolean shouldAutoSwitchPart(
            boolean autoSwitchEnabled,
            State state,
            String heldInstrument,
            String lastNonNullInstrument
    ) {
        return autoSwitchEnabled
                && state == State.STOPPED
                && heldInstrument != null
                && !heldInstrument.equals(lastNonNullInstrument);
    }

    public static SongData.PartData pickPartForSong(
            SongData song,
            String heldInstrument,
            String preferredPartId,
            boolean autoSwitchPart
    ) {
        if (song == null) {
            return null;
        }
        if (autoSwitchPart) {
            return song.findBestPartForInstrument(heldInstrument);
        }
        SongData.PartData kept = song.findPart(preferredPartId);
        if (kept != null) {
            return kept;
        }
        return song.findBestPartForInstrument(null);
    }

    // Lock-free getters used by HUD overlay
    public State getState() {
        return vState;
    }

    public long getPositionMs() {
        return vPosMs;
    }

    public long getDurationMs() {
        return vDurMs;
    }

    public String getHudTitle() {
        return vTitle;
    }

    public String getHudPartName() {
        return vPartName;
    }

    public String getLastNoteLabel() {
        if (System.currentTimeMillis() - vLastNoteWallMs > 1500L) {
            return "";
        }
        return vLastNote;
    }

    public long getCountdownRemainingMs() {
        State st = vState;
        if (st == State.COUNTDOWN_CLOCK || st == State.COUNTDOWN_CUE) {
            return Math.max(0L, vTargetEpochMs - System.currentTimeMillis());
        }
        return 0L;
    }

    public String getTransientStatus() {
        if (System.currentTimeMillis() > vStatusUntilMs) {
            return "";
        }
        return vStatusMessage;
    }

    public void setTransientStatus(String msg, long durationMs) {
        vStatusMessage = msg == null ? "" : msg;
        vStatusUntilMs = System.currentTimeMillis() + durationMs;
    }

    public synchronized SongData getCurrentSong() {
        return currentSong;
    }

    public synchronized SongData.PartData getCurrentPart() {
        return currentPart;
    }

    private void syncSnapshots() {
        vPosMs = (long) Math.max(0.0, songPosMs);
        vDurMs = currentSong != null ? currentSong.durationMs : 0L;
        vTitle = currentSong != null && currentSong.title != null ? currentSong.title : "";
        vPartName = currentPart != null && currentPart.name != null ? currentPart.name : "";
        vHasActiveReleases = !activeReleaseWallMs.isEmpty();
    }

    private void reanchorAt(double posMs, long nowNano) {
        songPosMs = Math.max(0.0, posMs);
        anchorSongPosMs = songPosMs;
        anchorNano = nowNano;
        vPosMs = (long) songPosMs;
    }

    public synchronized void onSpeedChanged() {
        if (vState == State.PLAYING) {
            // Re-anchor smoothly at current position so changing speed doesn't jump backwards/forwards
            reanchorAt(songPosMs, System.nanoTime());
        }
    }

    public synchronized void selectSongAndPart(SongData song, SongData.PartData part) {
        if (song == null) {
            stop(Minecraft.getInstance());
            currentSong = null;
            currentPart = null;
            preparedNotes = List.of();
            syncSnapshots();
            return;
        }
        boolean changed = currentSong != song || currentPart != part;
        if (changed) {
            Minecraft mc = Minecraft.getInstance();
            releaseAllOnMainThread(mc);
            currentSong = song;
            currentPart = part != null ? part : song.findBestPartForInstrument(null);
            rebuildPreparedNotes();
            reanchorAt(0.0, System.nanoTime());
            nextNoteIndex = 0;
            if (vState == State.PLAYING || vState == State.PAUSED) {
                vState = State.STOPPED;
            }
            if (song.fileName != null) {
                MusicConfig.get().lastSongFile = song.fileName;
            }
            if (currentPart != null && currentPart.id != null) {
                MusicConfig.get().lastPartId = currentPart.id;
            }
            MusicConfig.save();
            syncSnapshots();
        }
    }

    public synchronized void restoreLastSelection() {
        if (currentSong != null) {
            return;
        }
        List<SongData> all = SongLibrary.getOrderedSongs();
        if (all.isEmpty()) {
            return;
        }
        SongData song = SongLibrary.findByFileName(MusicConfig.get().lastSongFile);
        if (song == null) {
            song = all.get(0);
        }
        SongData.PartData part = song.findPart(MusicConfig.get().lastPartId);
        if (part == null) {
            Minecraft mc = Minecraft.getInstance();
            String held = (mc != null && mc.player != null) ? NoteNames.detectInstrument(mc.player.getMainHandItem()) : null;
            part = pickPartForSong(song, held, null, MusicConfig.get().autoSwitchPart);
        }
        currentSong = song;
        currentPart = part;
        rebuildPreparedNotes();
        reanchorAt(0.0, System.nanoTime());
        nextNoteIndex = 0;
        syncSnapshots();
    }

    private void rebuildPreparedNotes() {
        if (currentPart == null || currentPart.notes == null) {
            preparedNotes = List.of();
            return;
        }
        List<PreparedNote> list = new ArrayList<>(currentPart.notes.size());
        for (SongData.NoteEvent ev : currentPart.notes) {
            if (ev != null) {
                list.add(new PreparedNote(ev.t, ev.n, Math.max(45L, ev.d)));
            }
        }
        list.sort(Comparator.comparingLong(PreparedNote::t).thenComparingInt(PreparedNote::step));
        preparedNotes = list;
    }

    public synchronized void togglePlayPause(Minecraft mc) {
        if (currentSong == null || currentPart == null) {
            restoreLastSelection();
        }
        if (currentSong == null || currentPart == null) {
            notifyUser(mc, "§c[Музыка] Нет загруженных песен. Нажми ; чтобы открыть меню.");
            return;
        }
        State st = vState;
        if (st == State.PLAYING) {
            pause(mc);
        } else if (st == State.COUNTDOWN_CLOCK || st == State.COUNTDOWN_CUE || st == State.WAITING_CHAT_CUE) {
            stop(mc);
        } else {
            play(mc);
        }
    }

    public synchronized void play(Minecraft mc) {
        if (currentSong == null || currentPart == null) {
            restoreLastSelection();
        }
        if (currentSong == null || currentPart == null) {
            return;
        }
        if (!AriKeysBridge.isModLoaded()) {
            setTransientStatus("AriKeys не найден!", 3500L);
            notifyUser(mc, "§c[Музыка] AriKeys не установлен — отправка нот невозможна.");
            return;
        }
        if (AriKeysBridge.getMappedCount() == 0) {
            AriKeysBridge.refresh(true);
        }
        if (MusicConfig.get().requireInstrument && mc != null && mc.player != null) {
            String held = NoteNames.detectInstrument(mc.player.getMainHandItem());
            if (held == null) {
                setTransientStatus("Возьми инструмент в руку!", 3000L);
                notifyUser(mc, "§e[Музыка] Возьми музыкальный инструмент в основную руку!");
                return;
            }
        }
        double startPos = (songPosMs >= currentSong.durationMs - 10L) ? 0.0 : songPosMs;
        reanchorAt(startPos, System.nanoTime());
        syncIndexToPosition();
        lastCountdownSec = -1;
        syncSnapshots();
        vState = State.PLAYING;
        setTransientStatus("Играет: " + currentPart.name, 2000L);
    }

    public synchronized void pause(Minecraft mc) {
        if (vState == State.PLAYING) {
            vState = State.PAUSED;
            delayedPresses.clear();
            releaseAllOnMainThread(mc);
            syncSnapshots();
            setTransientStatus("Пауза", 1500L);
        }
    }

    public synchronized void stop(Minecraft mc) {
        vState = State.STOPPED;
        reanchorAt(0.0, System.nanoTime());
        nextNoteIndex = 0;
        lastCountdownSec = -1;
        delayedPresses.clear();
        vLastNote = "";
        releaseAllOnMainThread(mc);
        syncSnapshots();
        setTransientStatus("Остановлено", 1200L);
    }

    public synchronized boolean playNextSong(Minecraft mc) {
        List<SongData> ordered = SongLibrary.getOrderedSongs();
        if (ordered.isEmpty()) {
            stop(mc);
            return false;
        }
        int curIdx = currentSong != null ? ordered.indexOf(currentSong) : -1;
        SongData next = ordered.get((curIdx + 1) % ordered.size());
        String held = (mc != null && mc.player != null) ? NoteNames.detectInstrument(mc.player.getMainHandItem()) : null;
        String prefId = currentPart != null ? currentPart.id : MusicConfig.get().lastPartId;
        SongData.PartData part = pickPartForSong(next, held, prefId, MusicConfig.get().autoSwitchPart);
        playFromPosition(mc, next, part, 0L);
        return vState == State.PLAYING;
    }

    public synchronized void seekMs(long targetMs) {
        if (currentSong == null) {
            return;
        }
        long clamped = Math.max(0L, Math.min(currentSong.durationMs, targetMs));
        reanchorAt(clamped, System.nanoTime());
        delayedPresses.clear();
        syncIndexToPosition();
        releaseAllOnMainThread(Minecraft.getInstance());
        syncSnapshots();
    }

    public synchronized void playFromPosition(Minecraft mc, SongData song, SongData.PartData part, long startPosMs) {
        if (song == null) {
            return;
        }
        SongData.PartData chosen = part != null ? part : song.findBestPartForInstrument(null);
        if (chosen == null) {
            return;
        }
        if (!AriKeysBridge.isModLoaded()) {
            setTransientStatus("AriKeys не найден!", 3500L);
            notifyUser(mc, "§c[Музыка] AriKeys не установлен — отправка нот невозможна.");
            return;
        }
        if (AriKeysBridge.getMappedCount() == 0) {
            AriKeysBridge.refresh(true);
        }
        if (MusicConfig.get().requireInstrument && mc != null && mc.player != null) {
            if (NoteNames.detectInstrument(mc.player.getMainHandItem()) == null) {
                setTransientStatus("Возьми инструмент в руку!", 3000L);
                notifyUser(mc, "§e[Музыка] Возьми музыкальный инструмент в основную руку!");
                return;
            }
        }
        releaseAllOnMainThread(mc);
        currentSong = song;
        currentPart = chosen;
        rebuildPreparedNotes();
        long maxStart = Math.max(0L, song.durationMs - 200L);
        long start = Math.max(0L, Math.min(maxStart, startPosMs));
        reanchorAt(start, System.nanoTime());
        syncIndexToPosition();
        delayedPresses.clear();
        if (song.fileName != null) {
            MusicConfig.get().lastSongFile = song.fileName;
        }
        if (chosen.id != null) {
            MusicConfig.get().lastPartId = chosen.id;
        }
        MusicConfig.save();
        lastCountdownSec = -1;
        syncSnapshots();
        vState = State.PLAYING;
        String label = start > 0 ? "Подхват: " + SongData.formatTime(start) : "Играет: " + chosen.name;
        setTransientStatus(label, 2200L);
        if (start > 0) {
            notifyUser(mc, "§a[Музыка] Присоединился: §f" + song.title + " §7(" + chosen.name + ", " + SongData.formatTime(start) + ")");
        }
    }

    public synchronized void nudgeMs(long deltaMs) {
        if (currentSong == null) {
            return;
        }
        double next = Math.max(0.0, Math.min(currentSong.durationMs, songPosMs + deltaMs));
        reanchorAt(next, System.nanoTime());
        delayedPresses.clear();
        syncIndexToPosition();
        String sign = deltaMs >= 0 ? "+" : "";
        setTransientStatus("Сдвиг " + sign + deltaMs + " мс", 1400L);
    }

    public synchronized boolean joinLiveMatch(Minecraft mc, LiveSongMatcher.DetectedMatch match) {
        if (match == null || match.song() == null) {
            notifyUser(mc, "§e[Музыка] Рядом не обнаружена знакомая песня.");
            return false;
        }
        String held = (mc != null && mc.player != null)
                ? NoteNames.detectInstrument(mc.player.getMainHandItem()) : null;
        SongData.PartData chosen = pickJoinPart(match.song(), held, match.heardInstrument());
        long livePos = match.livePositionMs(System.currentTimeMillis(), MusicConfig.get().joinLatencyMs);
        playFromPosition(mc, match.song(), chosen, livePos);
        return vState == State.PLAYING;
    }

    private static SongData.PartData pickJoinPart(SongData song, String heldInst, String heardInst) {
        if (heldInst != null) {
            SongData.PartData byHeld = song.findBestPartForInstrument(heldInst);
            if (byHeld != null) {
                return byHeld;
            }
        }
        if (heardInst != null && song.parts != null) {
            for (SongData.PartData p : song.parts) {
                if (!heardInst.equalsIgnoreCase(p.instrument) && !"solo".equalsIgnoreCase(p.id)) {
                    return p;
                }
            }
        }
        return song.findBestPartForInstrument(heldInst);
    }

    public synchronized String copySyncCode(Minecraft mc) {
        if (currentSong == null) {
            restoreLastSelection();
        }
        if (currentSong == null) {
            notifyUser(mc, "§c[Музыка] Сначала выбери или запусти песню.");
            return null;
        }
        MusicConfig cfg = MusicConfig.get();
        String code = SyncCode.encode(currentSong, getPositionMs(), System.currentTimeMillis(), cfg.speed, cfg.transpose);
        if (mc != null && mc.keyboardHandler != null) {
            mc.keyboardHandler.setClipboard(code);
        }
        setTransientStatus("Код скопирован!", 2200L);
        notifyUser(mc, "§a[Музыка] Код подхвата скопирован: §f" + code);
        return code;
    }

    public synchronized boolean joinFromClipboard(Minecraft mc) {
        if (mc == null || mc.keyboardHandler == null) {
            return false;
        }
        String clip = mc.keyboardHandler.getClipboard();
        SyncCode.ParsedCode parsed = SyncCode.parse(clip);
        if (parsed == null) {
            setTransientStatus("Нет кода в буфере", 2200L);
            notifyUser(mc, "§c[Музыка] В буфере обмена нет кода подхвата [SM1|...].");
            return false;
        }
        SongData song = SyncCode.findMatchingSong(SongLibrary.getSongs(), parsed.songHash());
        if (song == null) {
            setTransientStatus("Песня не найдена!", 2600L);
            notifyUser(mc, "§c[Музыка] Песня из кода не найдена в твоей папке songs/.");
            return false;
        }
        MusicConfig cfg = MusicConfig.get();
        cfg.speed = parsed.speed();
        cfg.transpose = parsed.transpose();
        MusicConfig.save();

        String held = mc.player != null ? NoteNames.detectInstrument(mc.player.getMainHandItem()) : null;
        SongData.PartData chosen;
        if (song == currentSong && currentPart != null && (!cfg.autoSwitchPart || held == null || held.equalsIgnoreCase(currentPart.instrument))) {
            chosen = currentPart;
        } else {
            String prefId = currentPart != null ? currentPart.id : cfg.lastPartId;
            chosen = pickPartForSong(song, held, prefId, cfg.autoSwitchPart);
        }
        long targetPos = SyncCode.computeLivePosMs(parsed, System.currentTimeMillis(), cfg.joinLatencyMs);
        if (targetPos >= song.durationMs - 200L) {
            setTransientStatus("Песня уже закончилась", 2400L);
            notifyUser(mc, "§e[Музыка] Песня из кода уже закончилась.");
            return false;
        }
        playFromPosition(mc, song, chosen, targetPos);
        return vState == State.PLAYING;
    }

    public synchronized void startClockSync(Minecraft mc, int intervalSec) {
        if (currentSong == null || currentPart == null) {
            restoreLastSelection();
        }
        if (currentSong == null || currentPart == null) {
            notifyUser(mc, "§c[Музыка] Сначала выбери песню и партию.");
            return;
        }
        reanchorAt(0.0, System.nanoTime());
        nextNoteIndex = 0;
        delayedPresses.clear();
        releaseAllOnMainThread(mc);
        vTargetEpochMs = computeClockSyncTargetEpochMs(System.currentTimeMillis(), intervalSec);
        vState = State.COUNTDOWN_CLOCK;
        lastCountdownSec = -1;
        syncSnapshots();
        long waitSec = Math.max(1L, Math.round((vTargetEpochMs - System.currentTimeMillis()) / 1000.0));
        setTransientStatus("Синхр. старт через " + waitSec + "с", 2500L);
        notifyUser(mc, "§a[Музыка] Синхронный старт (UTC :" + String.format("%02d", intervalSec) + "с) — старт через " + waitSec + "с!");
    }

    public synchronized void toggleWaitForChatCue(Minecraft mc) {
        if (vState == State.WAITING_CHAT_CUE) {
            vState = State.STOPPED;
            setTransientStatus("Ожидание отменено", 1500L);
            return;
        }
        if (currentSong == null || currentPart == null) {
            restoreLastSelection();
        }
        if (currentSong == null || currentPart == null) {
            notifyUser(mc, "§c[Музыка] Сначала выбери песню и партию.");
            return;
        }
        reanchorAt(0.0, System.nanoTime());
        nextNoteIndex = 0;
        delayedPresses.clear();
        releaseAllOnMainThread(mc);
        vState = State.WAITING_CHAT_CUE;
        syncSnapshots();
        setTransientStatus("Жду: " + MusicConfig.get().chatSyncCue, 4000L);
        notifyUser(mc, "§b[Музыка] Ожидаю сигнал в чате: \"" + MusicConfig.get().chatSyncCue + "\"");
    }

    public synchronized void triggerChatCue(Minecraft mc) {
        if (currentSong == null || currentPart == null) {
            restoreLastSelection();
        }
        if (currentSong == null || currentPart == null) {
            notifyUser(mc, "§c[Музыка] Сначала выбери песню и партию.");
            return;
        }
        String cue = MusicConfig.get().chatSyncCue;
        if (mc != null && mc.getConnection() != null) {
            mc.getConnection().sendChat(cue);
        }
        beginCueCountdown(mc);
    }

    public synchronized void onIncomingChatMessage(String text) {
        if (vState != State.WAITING_CHAT_CUE || text == null || text.isBlank()) {
            return;
        }
        String cue = MusicConfig.get().chatSyncCue;
        if (text.contains(cue)) {
            beginCueCountdown(Minecraft.getInstance());
        }
    }

    private void beginCueCountdown(Minecraft mc) {
        reanchorAt(0.0, System.nanoTime());
        nextNoteIndex = 0;
        delayedPresses.clear();
        releaseAllOnMainThread(mc);
        long delayMs = MusicConfig.get().chatSyncDelayMs;
        vTargetEpochMs = System.currentTimeMillis() + delayMs;
        vState = State.COUNTDOWN_CUE;
        lastCountdownSec = -1;
        syncSnapshots();
        setTransientStatus("Старт по сигналу через " + (delayMs / 1000) + "с", 2500L);
        notifyUser(mc, "§a[Музыка] Сигнал получен! Старт через " + String.format("%.1f", delayMs / 1000.0) + "с.");
    }

    public void onClientTick(Minecraft mc) {
        if (mc == null || mc.player == null) {
            return;
        }
        String held = NoteNames.detectInstrument(mc.player.getMainHandItem());
        MusicConfig cfg = MusicConfig.get();

        synchronized (this) {
            // Auto-switch part only when stopped and actually changing to a different held instrument
            if (held != null) {
                if (shouldAutoSwitchPart(cfg.autoSwitchPart, vState, held, lastHeldInstrument) && currentSong != null) {
                    SongData.PartData best = currentSong.findBestPartForInstrument(held);
                    if (best != null && best != currentPart) {
                        currentPart = best;
                        rebuildPreparedNotes();
                        reanchorAt(0.0, System.nanoTime());
                        nextNoteIndex = 0;
                        cfg.lastPartId = best.id != null ? best.id : "";
                        syncSnapshots();
                        setTransientStatus("Партия: " + best.name, 1400L);
                    }
                }
                lastHeldInstrument = held;
            }

            if (vState == State.PLAYING && cfg.requireInstrument && held == null) {
                pause(mc);
                long now = System.currentTimeMillis();
                if (now - lastMissingInstrumentWarnMs > 2000L) {
                    lastMissingInstrumentWarnMs = now;
                    setTransientStatus("Пауза: инструмент убран", 2500L);
                    notifyUser(mc, "§e[Музыка] Пауза — инструмент не в основной руке.");
                }
            }
        }
    }

    public void onDisconnect(Minecraft mc) {
        stop(mc);
        lastHeldInstrument = null;
        AriKeysBridge.clearCache();
        LiveSongMatcher.INSTANCE.clear();
    }

    public void shutdown() {
        scheduler.shutdownNow();
    }

    private void syncIndexToPosition() {
        int idx = 0;
        long pos = (long) songPosMs;
        while (idx < preparedNotes.size() && preparedNotes.get(idx).t() < pos) {
            idx++;
        }
        nextNoteIndex = idx;
    }

    private void pollSafe() {
        // Zero-allocation fast path when idle
        State quickState = vState;
        if ((quickState == State.STOPPED || quickState == State.PAUSED || quickState == State.WAITING_CHAT_CUE)
                && !vHasActiveReleases) {
            return;
        }
        try {
            poll();
        } catch (Throwable t) {
            LOGGER.warn("Error in music scheduler poll", t);
        }
    }

    private void poll() {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null) {
            return;
        }
        long nowWall = System.currentTimeMillis();
        long nowNano = System.nanoTime();

        List<Integer> toRelease = null;
        List<int[]> toPress = null;
        boolean triggerNextSong = false;

        synchronized (this) {
            if (!activeReleaseWallMs.isEmpty()) {
                var it = activeReleaseWallMs.entrySet().iterator();
                while (it.hasNext()) {
                    var entry = it.next();
                    if (nowWall >= entry.getValue()) {
                        if (toRelease == null) {
                            toRelease = new ArrayList<>(4);
                        }
                        toRelease.add(entry.getKey());
                        it.remove();
                    }
                }
                vHasActiveReleases = !activeReleaseWallMs.isEmpty();
            }

            State st = vState;
            if (st == State.COUNTDOWN_CLOCK || st == State.COUNTDOWN_CUE) {
                long remaining = vTargetEpochMs - nowWall;
                if (remaining <= 0L) {
                    if (mc.player == null || mc.getConnection() == null) {
                        vState = State.STOPPED;
                    } else if (MusicConfig.get().requireInstrument && NoteNames.detectInstrument(mc.player.getMainHandItem()) == null) {
                        vState = State.STOPPED;
                        setTransientStatus("Отмена: нет инструмента", 2500L);
                        mc.execute(() -> notifyUser(mc, "§e[Музыка] Синхронный старт отменён — нет инструмента в руке."));
                    } else {
                        reanchorAt(0.0, nowNano);
                        nextNoteIndex = 0;
                        lastCountdownSec = -1;
                        vState = State.PLAYING;
                        setTransientStatus("♫ Поехали!", 1500L);
                    }
                } else {
                    int sec = (int) Math.ceil(remaining / 1000.0);
                    if (sec != lastCountdownSec && sec <= 5 && sec >= 1) {
                        lastCountdownSec = sec;
                        mc.execute(() -> {
                            if (mc.player != null) {
                                mc.player.sendOverlayMessage(Component.literal("§a♫ Старт через " + sec + "..."));
                            }
                        });
                    }
                }
            }

            if (vState == State.PLAYING && currentSong != null) {
                if (mc.player == null || mc.getConnection() == null) {
                    vState = State.STOPPED;
                } else {
                    MusicConfig cfg = MusicConfig.get();
                    double speed = cfg.speed;
                    songPosMs = computeAnchoredPosMs(anchorSongPosMs, anchorNano, nowNano, speed);
                    vPosMs = (long) Math.max(0.0, songPosMs);

                    if (!delayedPresses.isEmpty()) {
                        var it = delayedPresses.iterator();
                        while (it.hasNext()) {
                            DelayedPress dp = it.next();
                            if (nowWall >= dp.dueWallMs()) {
                                if (toPress == null) {
                                    toPress = new ArrayList<>(4);
                                }
                                toPress.add(new int[]{dp.step(), (int) dp.holdMs()});
                                it.remove();
                            }
                        }
                    }

                    int transpose = cfg.transpose;
                    int maxBurst = cfg.maxNotesPerBurst;
                    int burstCount = 0;

                    while (nextNoteIndex < preparedNotes.size()) {
                        PreparedNote note = preparedNotes.get(nextNoteIndex);
                        if (note.t() > songPosMs) {
                            break;
                        }
                        nextNoteIndex++;

                        // Skip notes stale by >250ms after a client freeze so we stay in sync without burst spam
                        if (songPosMs - note.t() > STALE_NOTE_SKIP_MS) {
                            continue;
                        }

                        int finalStep = NoteNames.transposeAndFold(note.step(), transpose);
                        long holdMs = Math.max(45L, Math.min(2500L, Math.round(note.d() / speed)));

                        if (burstCount < maxBurst) {
                            if (toPress == null) {
                                toPress = new ArrayList<>(4);
                            }
                            toPress.add(new int[]{finalStep, (int) holdMs});
                        } else {
                            long stagger = ((burstCount - maxBurst) + 1L) * 15L;
                            delayedPresses.add(new DelayedPress(finalStep, nowWall + stagger, holdMs));
                        }
                        burstCount++;
                    }

                    if (toPress != null) {
                        for (int[] p : toPress) {
                            int step = p[0];
                            int holdMs = p[1];
                            if (activeReleaseWallMs.containsKey(step)) {
                                if (toRelease == null) {
                                    toRelease = new ArrayList<>(4);
                                }
                                toRelease.add(step);
                            }
                            activeReleaseWallMs.put(step, nowWall + holdMs);
                            vLastNote = NoteNames.stepName(step);
                            vLastNoteWallMs = nowWall;
                        }
                        vHasActiveReleases = !activeReleaseWallMs.isEmpty();
                    }

                    if (songPosMs >= currentSong.durationMs && nextNoteIndex >= preparedNotes.size() && delayedPresses.isEmpty()) {
                        if ("loop".equals(cfg.playMode)) {
                            reanchorAt(0.0, nowNano);
                            nextNoteIndex = 0;
                        } else if ("next".equals(cfg.playMode)) {
                            triggerNextSong = true;
                            vState = State.STOPPED;
                            reanchorAt(0.0, nowNano);
                            nextNoteIndex = 0;
                        } else {
                            vState = State.STOPPED;
                            reanchorAt(0.0, nowNano);
                            nextNoteIndex = 0;
                            setTransientStatus("Песня завершена", 2000L);
                        }
                    }
                }
            }
        }

        if (toRelease != null || toPress != null) {
            final List<Integer> rel = toRelease;
            final List<int[]> prs = toPress;
            mc.execute(() -> {
                if (mc.player == null || mc.getConnection() == null) {
                    return;
                }
                if (rel != null) {
                    for (int step : rel) {
                        AriKeysBridge.releaseNote(step);
                    }
                }
                if (prs != null) {
                    for (int[] p : prs) {
                        AriKeysBridge.pressNote(p[0]);
                    }
                }
            });
        }

        if (triggerNextSong) {
            mc.execute(() -> playNextSong(mc));
        }
    }

    private void releaseAllOnMainThread(Minecraft mc) {
        activeReleaseWallMs.clear();
        vHasActiveReleases = false;
        if (mc != null) {
            mc.execute(AriKeysBridge::releaseAll);
        }
    }

    private static void notifyUser(Minecraft mc, String msg) {
        if (mc != null && mc.player != null) {
            mc.player.sendSystemMessage(Component.literal(msg));
        }
    }
}
