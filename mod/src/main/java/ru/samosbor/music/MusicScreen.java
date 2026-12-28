package ru.samosbor.music;

import com.mojang.blaze3d.Blaze3D;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class MusicScreen extends Screen {
    private static final int ROW_H = 22;
    private static final int PART_ROW_H = 21;
    private static final int STAR_COL_W = 14;

    private enum SourceFilter {
        ALL("Все"),
        FAV("★"),
        TAB("MID/GP"),
        AUDIO("MP3");

        final String label;

        SourceFilter(String label) {
            this.label = label;
        }

        SourceFilter next() {
            SourceFilter[] vals = values();
            return vals[(ordinal() + 1) % vals.length];
        }
    }

    private EditBox searchBox;
    private String searchQuery = "";
    private SourceFilter sourceFilter = SourceFilter.ALL;
    private final List<SongData> filteredSongs = new ArrayList<>();
    private SongData selectedSong;
    private SongData.PartData selectedPart;
    private int songScroll = 0;
    private int partScroll = 0;

    private SongData pendingDeleteSong = null;
    private long pendingDeleteUntilMs = 0L;

    private Button filterBtn;
    private Button favBtn;
    private Button deleteBtn;
    private Button autoSwitchBtn;
    private Button playPauseBtn;
    private Button syncClockBtn;
    private Button waitCueBtn;
    private Button playModeBtn;
    private Button reqInstBtn;
    private Button autoDetectBtn;
    private Button closeOnPlayBtn;
    private Button speedLabelBtn;
    private Button transposeLabelBtn;
    private Button joinLiveBtn;
    private Button nextMatchBtn;
    private Button reloadBtn;

    // Layout rects
    private int panelX, panelY, panelW, panelH;
    private int leftX, leftW, songListY, songListH;
    private int rightX, rightW, partListY, partListH;
    private int progX, progY, progW, progH;

    public MusicScreen() {
        super(Component.literal("Самосбор: Музыка"));
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    protected void init() {
        super.init();
        if (SongLibrary.getSongs().isEmpty() && !SongLibrary.isReloading()) {
            SongLibrary.reloadAsync(minecraft, this::refreshFilteredSongs);
        }
        AriKeysBridge.refresh(false);

        panelW = Math.min(564, width - 20);
        panelH = Math.min(392, height - 16);
        panelX = (width - panelW) / 2;
        panelY = (height - panelH) / 2;

        leftX = panelX + 10;
        leftW = Math.max(165, (panelW - 30) * 43 / 100);
        rightX = leftX + leftW + 10;
        rightW = panelX + panelW - 10 - rightX;

        int headerY = panelY + 8;
        addRenderableWidget(Button.builder(Component.literal("Папка"), b -> openSongsFolder())
                .bounds(panelX + panelW - 134, headerY, 54, 18).build());
        reloadBtn = addRenderableWidget(Button.builder(Component.literal("Обновить"), b -> {
            AriKeysBridge.refresh(true);
            SongLibrary.reloadAsync(minecraft, () -> {
                refreshFilteredSongs();
                MusicPlaybackEngine.INSTANCE.setTransientStatus("Список обновлён", 1400L);
            });
            updateButtonLabels();
        }).bounds(panelX + panelW - 76, headerY, 66, 18).build());

        // Left: Search box + Source filter button + Song list
        int filterW = 46;
        searchBox = new EditBox(font, leftX, panelY + 34, leftW - filterW - 3, 18, Component.literal("Поиск"));
        searchBox.setHint(Component.literal("Поиск..."));
        searchBox.setValue(searchQuery);
        searchBox.setResponder(q -> {
            searchQuery = q;
            songScroll = 0;
            refreshFilteredSongs();
        });
        addRenderableWidget(searchBox);

        filterBtn = addRenderableWidget(Button.builder(Component.literal(sourceFilter.label), b -> {
            sourceFilter = sourceFilter.next();
            songScroll = 0;
            refreshFilteredSongs();
            updateButtonLabels();
        }).bounds(leftX + leftW - filterW, panelY + 34, filterW, 18).build());

        songListY = panelY + 56;
        songListH = panelH - 56 - 30;

        // Right header action buttons: Favorite & Delete (2-click confirm)
        int actY = panelY + 32;
        int delW = 54;
        int favW = 20;
        favBtn = addRenderableWidget(Button.builder(Component.literal("☆"), b -> {
            if (selectedSong != null) {
                MusicConfig.get().toggleFavorite(selectedSong.fileName);
                refreshFilteredSongs();
                updateButtonLabels();
            }
        }).bounds(rightX + rightW - delW - favW - 3, actY, favW, 18).build());
        deleteBtn = addRenderableWidget(Button.builder(Component.literal("✕"), b -> onDeleteClicked())
                .bounds(rightX + rightW - delW, actY, delW, 18).build());

        int autoSwitchW = 88;
        autoSwitchBtn = addRenderableWidget(Button.builder(Component.literal("Автовыбор:✓"), b -> {
            MusicConfig cfg = MusicConfig.get();
            cfg.autoSwitchPart = !cfg.autoSwitchPart;
            MusicConfig.save();
            MusicPlaybackEngine.INSTANCE.setTransientStatus(
                    cfg.autoSwitchPart ? "Автовыбор партии: ВКЛ" : "Автовыбор партии: ВЫКЛ",
                    1600L
            );
            updateButtonLabels();
        }).bounds(rightX + rightW - autoSwitchW, panelY + 52, autoSwitchW, 18).build());

        // Right: Parts list
        partListY = panelY + 72;
        partListH = 94;

        // Row 1: Playback (Play/Pause, Stop, Next)
        int btnY1 = partListY + partListH + 6;
        int b1Gap = 3;
        int playW = (rightW - b1Gap * 2) * 44 / 100;
        int stopW = (rightW - b1Gap * 2) * 28 / 100;
        int nextSongW = rightW - playW - stopW - b1Gap * 2;
        playPauseBtn = addRenderableWidget(Button.builder(Component.literal("▶ Играть"), b -> onPlayPauseClicked())
                .bounds(rightX, btnY1, playW, 20).build());
        addRenderableWidget(Button.builder(Component.literal("■ Стоп"), b -> {
            MusicPlaybackEngine.INSTANCE.stop(minecraft);
            updateButtonLabels();
        }).bounds(rightX + playW + b1Gap, btnY1, stopW, 20).build());
        addRenderableWidget(Button.builder(Component.literal("⏭ След."), b -> {
            if (MusicPlaybackEngine.INSTANCE.playNextSong(minecraft)) {
                selectedSong = MusicPlaybackEngine.INSTANCE.getCurrentSong();
                selectedPart = MusicPlaybackEngine.INSTANCE.getCurrentPart();
                if (MusicConfig.get().closeOnPlay && minecraft != null) {
                    minecraft.gui.setScreen(null);
                }
            }
            updateButtonLabels();
        }).bounds(rightX + playW + stopW + b1Gap * 2, btnY1, nextSongW, 20).build());

        // Row 2: Sync start
        int btnY2 = btnY1 + 24;
        int third = (rightW - 8) / 3;
        syncClockBtn = addRenderableWidget(Button.builder(Component.literal("⏱ :05с"), b -> {
            syncSelectionToEngine();
            MusicPlaybackEngine.INSTANCE.startClockSync(minecraft, MusicConfig.get().syncIntervalSec);
            if (MusicConfig.get().closeOnPlay && minecraft != null) {
                minecraft.gui.setScreen(null);
            }
        }).bounds(rightX, btnY2, third, 18).build());
        waitCueBtn = addRenderableWidget(Button.builder(Component.literal("📡 Ждать"), b -> {
            syncSelectionToEngine();
            MusicPlaybackEngine.INSTANCE.toggleWaitForChatCue(minecraft);
            updateButtonLabels();
        }).bounds(rightX + third + 4, btnY2, third, 18).build());
        addRenderableWidget(Button.builder(Component.literal("📢 Старт"), b -> {
            syncSelectionToEngine();
            MusicPlaybackEngine.INSTANCE.triggerChatCue(minecraft);
            if (MusicConfig.get().closeOnPlay && minecraft != null) {
                minecraft.gui.setScreen(null);
            }
        }).bounds(rightX + (third + 4) * 2, btnY2, rightW - (third + 4) * 2, 18).build());

        // Row 3: Speed & Transpose (with quick -12 / +12 octave buttons)
        int tuneY = btnY2 + 22;
        int speedAreaW = Math.max(88, rightW * 38 / 100);
        addRenderableWidget(Button.builder(Component.literal("-"), b -> {
            MusicConfig.get().speed -= 0.05;
            MusicConfig.save();
            MusicPlaybackEngine.INSTANCE.onSpeedChanged();
            updateButtonLabels();
        }).bounds(rightX, tuneY, 18, 18).build());
        speedLabelBtn = addRenderableWidget(Button.builder(Component.literal("1.00x"), b -> {
            MusicConfig.get().speed = 1.0;
            MusicConfig.save();
            MusicPlaybackEngine.INSTANCE.onSpeedChanged();
            updateButtonLabels();
        }).bounds(rightX + 20, tuneY, speedAreaW - 40, 18).build());
        addRenderableWidget(Button.builder(Component.literal("+"), b -> {
            MusicConfig.get().speed += 0.05;
            MusicConfig.save();
            MusicPlaybackEngine.INSTANCE.onSpeedChanged();
            updateButtonLabels();
        }).bounds(rightX + speedAreaW - 18, tuneY, 18, 18).build());

        int tX = rightX + speedAreaW + 5;
        int tW = rightW - speedAreaW - 5;
        int octW = 24;
        int stepW = 16;
        int labelW = Math.max(28, tW - octW * 2 - stepW * 2 - 8);
        addRenderableWidget(Button.builder(Component.literal("-12"), b -> {
            MusicConfig.get().transpose -= 12;
            MusicConfig.save();
            updateButtonLabels();
        }).bounds(tX, tuneY, octW, 18).build());
        addRenderableWidget(Button.builder(Component.literal("-"), b -> {
            MusicConfig.get().transpose -= 1;
            MusicConfig.save();
            updateButtonLabels();
        }).bounds(tX + octW + 2, tuneY, stepW, 18).build());
        transposeLabelBtn = addRenderableWidget(Button.builder(Component.literal("0 пт"), b -> {
            MusicConfig.get().transpose = 0;
            MusicConfig.save();
            updateButtonLabels();
        }).bounds(tX + octW + stepW + 4, tuneY, labelW, 18).build());
        addRenderableWidget(Button.builder(Component.literal("+"), b -> {
            MusicConfig.get().transpose += 1;
            MusicConfig.save();
            updateButtonLabels();
        }).bounds(tX + octW + stepW + labelW + 6, tuneY, stepW, 18).build());
        addRenderableWidget(Button.builder(Component.literal("+12"), b -> {
            MusicConfig.get().transpose += 12;
            MusicConfig.save();
            updateButtonLabels();
        }).bounds(tX + tW - octW, tuneY, octW, 18).build());

        // Row 4: 4 compact toggles
        int togY = tuneY + 22;
        int qGap = 3;
        int togW = (rightW - qGap * 3) / 4;
        playModeBtn = addRenderableWidget(Button.builder(Component.literal("1×"), b -> {
            MusicConfig.get().cyclePlayMode();
            updateButtonLabels();
        }).bounds(rightX, togY, togW, 18).build());
        reqInstBtn = addRenderableWidget(Button.builder(Component.literal("Инстр."), b -> {
            MusicConfig.get().requireInstrument = !MusicConfig.get().requireInstrument;
            MusicConfig.save();
            updateButtonLabels();
        }).bounds(rightX + togW + qGap, togY, togW, 18).build());
        autoDetectBtn = addRenderableWidget(Button.builder(Component.literal("Поиск"), b -> {
            MusicConfig.get().autoDetectLive = !MusicConfig.get().autoDetectLive;
            MusicConfig.save();
            if (!MusicConfig.get().autoDetectLive) {
                LiveSongMatcher.INSTANCE.clear();
            }
            updateButtonLabels();
        }).bounds(rightX + (togW + qGap) * 2, togY, togW, 18).build());
        closeOnPlayBtn = addRenderableWidget(Button.builder(Component.literal("Закр."), b -> {
            MusicConfig.get().closeOnPlay = !MusicConfig.get().closeOnPlay;
            MusicConfig.save();
            updateButtonLabels();
        }).bounds(rightX + (togW + qGap) * 3, togY, rightW - (togW + qGap) * 3, 18).build());

        // Row 5: Live audio-free join
        int joinY = togY + 22;
        int nextW = 24;
        joinLiveBtn = addRenderableWidget(Button.builder(Component.literal("🎧 Слушаю ноты..."), b -> {
            LiveSongMatcher.DetectedMatch match = LiveSongMatcher.INSTANCE.getCurrentMatch();
            if (match != null) {
                boolean joined = MusicPlaybackEngine.INSTANCE.joinLiveMatch(minecraft, match);
                if (joined) {
                    selectedSong = MusicPlaybackEngine.INSTANCE.getCurrentSong();
                    selectedPart = MusicPlaybackEngine.INSTANCE.getCurrentPart();
                    if (MusicConfig.get().closeOnPlay && minecraft != null) {
                        minecraft.gui.setScreen(null);
                    }
                }
            } else {
                MusicPlaybackEngine.INSTANCE.setTransientStatus("Пока не слышу нот рядом", 2000L);
            }
            updateButtonLabels();
        }).bounds(rightX, joinY, rightW - nextW - 4, 18).build());
        nextMatchBtn = addRenderableWidget(Button.builder(Component.literal("↻"), b -> {
            LiveSongMatcher.DetectedMatch next = LiveSongMatcher.INSTANCE.cycleNextMatch();
            if (next != null) {
                if (MusicPlaybackEngine.INSTANCE.getState() == MusicPlaybackEngine.State.PLAYING
                        && MusicPlaybackEngine.INSTANCE.getCurrentSong() == next.song()) {
                    long livePos = next.livePositionMs(System.currentTimeMillis(), MusicConfig.get().joinLatencyMs);
                    MusicPlaybackEngine.INSTANCE.seekMs(livePos);
                }
                updateButtonLabels();
            }
        }).bounds(rightX + rightW - nextW, joinY, nextW, 18).build());

        // Row 6: Clipboard drop-in code & timing nudge
        int codeY = joinY + 22;
        int codeW = (rightW - qGap * 3) * 28 / 100;
        int pasteW = (rightW - qGap * 3) * 32 / 100;
        int nudgeW = (rightW - codeW - pasteW - qGap * 3) / 2;
        addRenderableWidget(Button.builder(Component.literal("📋 Код"), b -> {
            syncSelectionToEngine();
            MusicPlaybackEngine.INSTANCE.copySyncCode(minecraft);
            updateButtonLabels();
        }).bounds(rightX, codeY, codeW, 18).build());
        addRenderableWidget(Button.builder(Component.literal("📥 Вставить"), b -> {
            boolean joined = MusicPlaybackEngine.INSTANCE.joinFromClipboard(minecraft);
            if (joined) {
                selectedSong = MusicPlaybackEngine.INSTANCE.getCurrentSong();
                selectedPart = MusicPlaybackEngine.INSTANCE.getCurrentPart();
                if (MusicConfig.get().closeOnPlay && minecraft != null) {
                    minecraft.gui.setScreen(null);
                }
            }
            updateButtonLabels();
        }).bounds(rightX + codeW + qGap, codeY, pasteW, 18).build());
        addRenderableWidget(Button.builder(Component.literal("-25мс"), b -> {
            MusicPlaybackEngine.INSTANCE.nudgeMs(-25L);
            updateButtonLabels();
        }).bounds(rightX + codeW + pasteW + qGap * 2, codeY, nudgeW, 18).build());
        addRenderableWidget(Button.builder(Component.literal("+25мс"), b -> {
            MusicPlaybackEngine.INSTANCE.nudgeMs(25L);
            updateButtonLabels();
        }).bounds(rightX + codeW + pasteW + nudgeW + qGap * 3, codeY,
                rightW - (codeW + pasteW + nudgeW + qGap * 3), 18).build());

        // Bottom progress bar
        progX = panelX + 10;
        progY = panelY + panelH - 22;
        progW = panelW - 20;
        progH = 10;

        MusicPlaybackEngine.INSTANCE.restoreLastSelection();
        selectedSong = MusicPlaybackEngine.INSTANCE.getCurrentSong();
        selectedPart = MusicPlaybackEngine.INSTANCE.getCurrentPart();
        refreshFilteredSongs();
        updateButtonLabels();
    }

    private void onDeleteClicked() {
        if (selectedSong == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (pendingDeleteSong == selectedSong && now <= pendingDeleteUntilMs) {
            SongData victim = selectedSong;
            pendingDeleteSong = null;
            pendingDeleteUntilMs = 0L;
            if (MusicPlaybackEngine.INSTANCE.getCurrentSong() == victim) {
                MusicPlaybackEngine.INSTANCE.stop(minecraft);
                MusicPlaybackEngine.INSTANCE.selectSongAndPart(null, null);
            }
            if (SongLibrary.deleteSong(victim)) {
                MusicPlaybackEngine.INSTANCE.setTransientStatus("Удалено: " + victim.title, 2000L);
                selectedSong = null;
                selectedPart = null;
                refreshFilteredSongs();
            } else {
                MusicPlaybackEngine.INSTANCE.setTransientStatus("Не удалось удалить", 2200L);
            }
        } else {
            pendingDeleteSong = selectedSong;
            pendingDeleteUntilMs = now + 3000L;
        }
        updateButtonLabels();
    }

    private boolean matchesFilter(SongData s) {
        if (sourceFilter == SourceFilter.FAV) {
            return MusicConfig.get().isFavorite(s.fileName);
        }
        String src = s.source == null ? "" : s.source.toLowerCase(Locale.ROOT);
        if (sourceFilter == SourceFilter.TAB) {
            return src.equals("midi") || src.equals("gp");
        }
        if (sourceFilter == SourceFilter.AUDIO) {
            return src.startsWith("audio") || src.startsWith("yourmt3");
        }
        return true;
    }

    private void refreshFilteredSongs() {
        filteredSongs.clear();
        String q = searchQuery == null ? "" : searchQuery.trim().toLowerCase(Locale.ROOT);
        for (SongData s : SongLibrary.getOrderedSongs()) {
            if (!matchesFilter(s)) {
                continue;
            }
            if (q.isEmpty()
                    || (s.title != null && s.title.toLowerCase(Locale.ROOT).contains(q))
                    || (s.fileName != null && s.fileName.toLowerCase(Locale.ROOT).contains(q))) {
                filteredSongs.add(s);
            }
        }
        if (selectedSong != null && !filteredSongs.contains(selectedSong)) {
            selectedSong = filteredSongs.isEmpty() ? null : filteredSongs.get(0);
            autoPickPartForSelectedSong();
        } else if (selectedSong == null && !filteredSongs.isEmpty()) {
            selectedSong = filteredSongs.get(0);
            autoPickPartForSelectedSong();
        }
        clampScrolls();
    }

    private void autoPickPartForSelectedSong() {
        if (selectedSong == null) {
            selectedPart = null;
            return;
        }
        String held = (minecraft != null && minecraft.player != null)
                ? NoteNames.detectInstrument(minecraft.player.getMainHandItem()) : null;
        String preferredId = selectedPart != null ? selectedPart.id : MusicConfig.get().lastPartId;
        selectedPart = MusicPlaybackEngine.pickPartForSong(
                selectedSong, held, preferredId, MusicConfig.get().autoSwitchPart);
        partScroll = 0;
    }

    private void syncSelectionToEngine() {
        if (selectedSong != null) {
            MusicPlaybackEngine.INSTANCE.selectSongAndPart(selectedSong, selectedPart);
        }
    }

    private void onPlayPauseClicked() {
        MusicPlaybackEngine engine = MusicPlaybackEngine.INSTANCE;
        boolean sameSelection = selectedSong == engine.getCurrentSong() && selectedPart == engine.getCurrentPart();
        if (!sameSelection) {
            syncSelectionToEngine();
            engine.play(minecraft);
        } else {
            engine.togglePlayPause(minecraft);
        }
        updateButtonLabels();
        if (engine.getState() == MusicPlaybackEngine.State.PLAYING && MusicConfig.get().closeOnPlay && minecraft != null) {
            minecraft.gui.setScreen(null);
        }
    }

    private void updateButtonLabels() {
        MusicPlaybackEngine.State st = MusicPlaybackEngine.INSTANCE.getState();
        MusicConfig cfg = MusicConfig.get();
        if (filterBtn != null) {
            filterBtn.setMessage(Component.literal(sourceFilter.label));
        }
        if (reloadBtn != null) {
            reloadBtn.active = !SongLibrary.isReloading();
            reloadBtn.setMessage(Component.literal(SongLibrary.isReloading() ? "..." : "Обновить"));
        }
        if (favBtn != null) {
            boolean isFav = selectedSong != null && cfg.isFavorite(selectedSong.fileName);
            favBtn.setMessage(Component.literal(isFav ? "★" : "☆"));
            favBtn.active = selectedSong != null;
        }
        if (deleteBtn != null) {
            boolean confirming = selectedSong != null && pendingDeleteSong == selectedSong
                    && System.currentTimeMillis() <= pendingDeleteUntilMs;
            if (!confirming && pendingDeleteSong != null && System.currentTimeMillis() > pendingDeleteUntilMs) {
                pendingDeleteSong = null;
            }
            deleteBtn.setMessage(Component.literal(confirming ? "Точно?" : "✕"));
            deleteBtn.active = selectedSong != null;
        }
        if (autoSwitchBtn != null) {
            autoSwitchBtn.setMessage(Component.literal(cfg.autoSwitchPart ? "Автовыбор:✓" : "Автовыбор:×"));
        }
        if (playPauseBtn != null) {
            playPauseBtn.setMessage(Component.literal(st == MusicPlaybackEngine.State.PLAYING ? "⏸ Пауза" : "▶ Играть"));
        }
        if (syncClockBtn != null) {
            syncClockBtn.setMessage(Component.literal(String.format("⏱ :%02dс", cfg.syncIntervalSec)));
        }
        if (waitCueBtn != null) {
            waitCueBtn.setMessage(Component.literal(st == MusicPlaybackEngine.State.WAITING_CHAT_CUE ? "📡 Жду..." : "📡 Ждать"));
        }
        if (speedLabelBtn != null) {
            speedLabelBtn.setMessage(Component.literal(String.format(Locale.ROOT, "%.2fx", cfg.speed)));
        }
        if (transposeLabelBtn != null) {
            transposeLabelBtn.setMessage(Component.literal((cfg.transpose >= 0 ? "+" : "") + cfg.transpose + "пт"));
        }
        if (playModeBtn != null) {
            String pm = switch (cfg.playMode) {
                case "loop" -> "↻ Повт.";
                case "next" -> "⏭ Авто";
                default -> "1× Раз";
            };
            playModeBtn.setMessage(Component.literal(pm));
        }
        if (reqInstBtn != null) {
            reqInstBtn.setMessage(Component.literal(cfg.requireInstrument ? "Инстр:✓" : "Инстр:×"));
        }
        if (autoDetectBtn != null) {
            autoDetectBtn.setMessage(Component.literal(cfg.autoDetectLive ? "Поиск:✓" : "Поиск:×"));
        }
        if (closeOnPlayBtn != null) {
            closeOnPlayBtn.setMessage(Component.literal(cfg.closeOnPlay ? "Закр:✓" : "Закр:×"));
        }
        if (joinLiveBtn != null) {
            if (!cfg.autoDetectLive) {
                joinLiveBtn.setMessage(Component.literal("🎧 Автопоиск выключен"));
                joinLiveBtn.active = false;
            } else {
                LiveSongMatcher.DetectedMatch match = LiveSongMatcher.INSTANCE.getCurrentMatch();
                if (match != null) {
                    long livePos = match.livePositionMs(System.currentTimeMillis(), cfg.joinLatencyMs);
                    int total = LiveSongMatcher.INSTANCE.getMatches().size();
                    int idx = LiveSongMatcher.INSTANCE.getCurrentMatchIndex() + 1;
                    String suffix = total > 1 ? " [" + idx + "/" + total + "]" : "";
                    String label = "⚡ " + trim(match.song().title, Math.max(40, joinLiveBtn.getWidth() - 62))
                            + " " + SongData.formatTime(livePos) + suffix;
                    joinLiveBtn.setMessage(Component.literal(label));
                    joinLiveBtn.active = true;
                } else {
                    int heard = LiveSongMatcher.INSTANCE.getHeardCount();
                    joinLiveBtn.setMessage(Component.literal(heard > 0 ? "🎧 Слушаю (" + heard + " нот)..." : "🎧 Слушаю ноты рядом..."));
                    joinLiveBtn.active = false;
                }
            }
        }
        if (nextMatchBtn != null) {
            nextMatchBtn.active = cfg.autoDetectLive && LiveSongMatcher.INSTANCE.getMatches().size() > 1;
        }
    }

    private void openSongsFolder() {
        try {
            Path dir = MusicConfig.getSongsDir();
            Files.createDirectories(dir);
            Blaze3D.openPath(dir);
        } catch (Throwable t) {
            MusicPlaybackEngine.INSTANCE.setTransientStatus("Не удалось открыть папку", 2500L);
        }
    }

    private void clampScrolls() {
        int maxSongScroll = Math.max(0, filteredSongs.size() * ROW_H - songListH);
        songScroll = Math.max(0, Math.min(maxSongScroll, songScroll));
        int partCount = selectedSong != null ? selectedSong.parts.size() : 0;
        int maxPartScroll = Math.max(0, partCount * PART_ROW_H - partListH);
        partScroll = Math.max(0, Math.min(maxPartScroll, partScroll));
    }

    @Override
    public void tick() {
        super.tick();
        updateButtonLabels();
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor gui, int mouseX, int mouseY, float partialTick) {
        gui.fill(0, 0, width, height, 0x88000000);

        gui.fill(panelX, panelY, panelX + panelW, panelY + panelH, 0xF0171A20);
        gui.outline(panelX, panelY, panelW, panelH, 0xFF454E5B);

        gui.text(font, "♫ Самосбор: Музыка", panelX + 10, panelY + 12, 0xFFFFFFFF);
        int mapped = AriKeysBridge.getMappedCount();
        String akBadge;
        int akColor;
        if (!AriKeysBridge.isModLoaded()) {
            akBadge = "AriKeys: нет";
            akColor = 0xFFFF6B6B;
        } else if (mapped >= 25) {
            akBadge = "AriKeys: 25/25";
            akColor = 0xFF69DB7C;
        } else {
            akBadge = "AriKeys: " + mapped + "/25";
            akColor = 0xFFFFD43B;
        }
        String heldId = (minecraft != null && minecraft.player != null)
                ? NoteNames.detectInstrument(minecraft.player.getMainHandItem()) : null;
        String heldText = "В руке: " + (heldId != null ? NoteNames.instrumentLabelRu(heldId) : "—");
        gui.text(font, akBadge + "  |  " + heldText, panelX + 128, panelY + 12, akColor);

        // Left song list
        gui.fill(leftX, songListY, leftX + leftW, songListY + songListH, 0xFF101216);
        gui.outline(leftX, songListY, leftW, songListH, 0xFF2E343E);

        MusicConfig cfg = MusicConfig.get();
        gui.enableScissor(leftX + 1, songListY + 1, leftX + leftW - 1, songListY + songListH - 1);
        if (filteredSongs.isEmpty()) {
            String emptyMsg = SongLibrary.isReloading() ? "Загрузка..." : "Пусто (перетащи .json/.mid)";
            gui.centeredText(font, emptyMsg, leftX + leftW / 2, songListY + 24, 0xFF8B949E);
        } else {
            for (int i = 0; i < filteredSongs.size(); i++) {
                SongData s = filteredSongs.get(i);
                int ry = songListY + i * ROW_H - songScroll;
                if (ry + ROW_H < songListY || ry > songListY + songListH) {
                    continue;
                }
                boolean sel = s == selectedSong;
                boolean hov = mouseX >= leftX && mouseX < leftX + leftW && mouseY >= ry && mouseY < ry + ROW_H;
                int bg = sel ? 0xFF2A4A3A : (hov ? 0xFF1F252E : 0x00000000);
                if (bg != 0) {
                    gui.fill(leftX + 1, ry + 1, leftX + leftW - 1, ry + ROW_H - 1, bg);
                }
                boolean fav = cfg.isFavorite(s.fileName);
                gui.text(font, fav ? "★" : "☆", leftX + 4, ry + 7, fav ? 0xFFFFD43B : 0xFF4F5966);

                String tag = switch (s.source == null ? "" : s.source.toLowerCase(Locale.ROOT)) {
                    case "midi" -> "[MID]";
                    case "gp" -> "[GP]";
                    case "yourmt3", "yourmt3-raw" -> "[AI]";
                    case "audio-chords" -> "[CH]";
                    default -> "[JSON]";
                };
                String dur = SongData.formatTime(s.durationMs);
                int rightMetaW = font.width(dur) + 6;
                int tx = leftX + STAR_COL_W + 2;
                gui.text(font, trim(s.title, leftW - STAR_COL_W - rightMetaW - 6), tx, ry + 3, sel ? 0xFFFFFFFF : 0xFFD0D7DE);
                gui.text(font, tag + " " + s.parts.size() + " п.", tx, ry + 12, 0xFF7D8590);
                gui.text(font, dur, leftX + leftW - font.width(dur) - 4, ry + 7, 0xFF8B949E);
            }
        }
        gui.disableScissor();

        // Right header info
        if (selectedSong != null) {
            gui.text(font, trim(selectedSong.title, rightW - 84), rightX, panelY + 36, 0xFFFFFFFF);
            String meta = String.format(Locale.ROOT, "BPM: %.0f | %s", selectedSong.bpm, SongData.formatTime(selectedSong.durationMs));
            gui.text(font, trim(meta, rightW - 92), rightX, panelY + 57, 0xFF9EA7B3);
        } else {
            gui.text(font, "Выбери песню слева", rightX, panelY + 38, 0xFF8B949E);
        }

        // Right parts frame
        gui.fill(rightX, partListY, rightX + rightW, partListY + partListH, 0xFF101216);
        gui.outline(rightX, partListY, rightW, partListH, 0xFF2E343E);
        if (selectedSong != null) {
            gui.enableScissor(rightX + 1, partListY + 1, rightX + rightW - 1, partListY + partListH - 1);
            for (int i = 0; i < selectedSong.parts.size(); i++) {
                SongData.PartData p = selectedSong.parts.get(i);
                int ry = partListY + i * PART_ROW_H - partScroll;
                if (ry + PART_ROW_H < partListY || ry > partListY + partListH) {
                    continue;
                }
                boolean sel = p == selectedPart;
                boolean matchesHeld = heldId != null && (heldId.equalsIgnoreCase(p.instrument) || heldId.equalsIgnoreCase(p.id));
                boolean hov = mouseX >= rightX && mouseX < rightX + rightW && mouseY >= ry && mouseY < ry + PART_ROW_H;
                int bg = sel ? 0xFF24435C : (hov ? 0xFF1F252E : 0x00000000);
                if (bg != 0) {
                    gui.fill(rightX + 1, ry + 1, rightX + rightW - 1, ry + PART_ROW_H - 1, bg);
                }
                String label = (matchesHeld ? "★ " : "") + p.name;
                String count = p.notes.size() + " нот";
                gui.text(font, trim(label, rightW - font.width(count) - 12), rightX + 6, ry + 6,
                        matchesHeld ? 0xFF7CE89E : (sel ? 0xFFFFFFFF : 0xFFD0D7DE));
                gui.text(font, count, rightX + rightW - font.width(count) - 5, ry + 6, 0xFF8B949E);
            }
            gui.disableScissor();
        }

        // Progress bar
        MusicPlaybackEngine engine = MusicPlaybackEngine.INSTANCE;
        long pos = engine.getPositionMs();
        long dur = Math.max(1L, selectedSong != null ? selectedSong.durationMs : engine.getDurationMs());
        gui.fill(progX, progY, progX + progW, progY + progH, 0xFF262B33);
        int fillW = (int) Math.round(progW * Math.min(1.0, (double) pos / dur));
        if (fillW > 0) {
            gui.fill(progX, progY, progX + fillW, progY + progH,
                    engine.getState() == MusicPlaybackEngine.State.PLAYING ? 0xFF4FB872 : 0xFF4C8EDB);
        }
        gui.outline(progX, progY, progW, progH, 0xFF454E5B);

        String timeText = SongData.formatTime(pos) + " / " + SongData.formatTime(dur);
        String status = engine.getTransientStatus();
        String note = engine.getLastNoteLabel();
        if (!note.isEmpty() && engine.getState() == MusicPlaybackEngine.State.PLAYING) {
            status = "♫ " + note;
        } else if (engine.getState() == MusicPlaybackEngine.State.COUNTDOWN_CLOCK || engine.getState() == MusicPlaybackEngine.State.COUNTDOWN_CUE) {
            status = String.format(Locale.ROOT, "Старт через %.1fс", engine.getCountdownRemainingMs() / 1000.0);
        } else if (engine.getState() == MusicPlaybackEngine.State.WAITING_CHAT_CUE) {
            status = "Жду в чате: \"" + cfg.chatSyncCue + "\"";
        }
        gui.text(font, timeText, progX + 4, progY + 1, 0xFFFFFFFF);
        if (!status.isEmpty()) {
            gui.text(font, status, progX + progW - font.width(status) - 4, progY + 1, 0xFFFFD479);
        }

        super.extractRenderState(gui, mouseX, mouseY, partialTick);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean isDoubleClick) {
        if (super.mouseClicked(event, isDoubleClick)) {
            return true;
        }
        double mx = event.x();
        double my = event.y();

        if (mx >= leftX && mx < leftX + leftW && my >= songListY && my < songListY + songListH) {
            int idx = (int) ((my - songListY + songScroll) / ROW_H);
            if (idx >= 0 && idx < filteredSongs.size()) {
                SongData clicked = filteredSongs.get(idx);
                if (mx < leftX + STAR_COL_W) {
                    MusicConfig.get().toggleFavorite(clicked.fileName);
                    refreshFilteredSongs();
                    updateButtonLabels();
                    return true;
                }
                selectedSong = clicked;
                pendingDeleteSong = null;
                autoPickPartForSelectedSong();
                syncSelectionToEngine();
                updateButtonLabels();
                if (isDoubleClick) {
                    onPlayPauseClicked();
                }
                return true;
            }
        }

        if (selectedSong != null && mx >= rightX && mx < rightX + rightW && my >= partListY && my < partListY + partListH) {
            int idx = (int) ((my - partListY + partScroll) / PART_ROW_H);
            if (idx >= 0 && idx < selectedSong.parts.size()) {
                selectedPart = selectedSong.parts.get(idx);
                syncSelectionToEngine();
                if (isDoubleClick) {
                    onPlayPauseClicked();
                }
                return true;
            }
        }

        if (mx >= progX && mx < progX + progW && my >= progY && my < progY + progH && selectedSong != null) {
            double ratio = Math.max(0.0, Math.min(1.0, (mx - progX) / progW));
            syncSelectionToEngine();
            MusicPlaybackEngine.INSTANCE.seekMs(Math.round(ratio * selectedSong.durationMs));
            return true;
        }
        return false;
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (mouseX >= leftX && mouseX < leftX + leftW && mouseY >= songListY && mouseY < songListY + songListH) {
            songScroll -= (int) Math.round(scrollY * ROW_H);
            clampScrolls();
            return true;
        }
        if (mouseX >= rightX && mouseX < rightX + rightW && mouseY >= partListY && mouseY < partListY + partListH) {
            partScroll -= (int) Math.round(scrollY * PART_ROW_H);
            clampScrolls();
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (super.keyPressed(event)) {
            return true;
        }
        if (searchBox == null || !searchBox.isFocused()) {
            if (event.hasControlDown() && event.key() == InputConstants.KEY_V) {
                boolean joined = MusicPlaybackEngine.INSTANCE.joinFromClipboard(minecraft);
                if (joined) {
                    selectedSong = MusicPlaybackEngine.INSTANCE.getCurrentSong();
                    selectedPart = MusicPlaybackEngine.INSTANCE.getCurrentPart();
                    if (MusicConfig.get().closeOnPlay && minecraft != null) {
                        minecraft.gui.setScreen(null);
                    }
                }
                updateButtonLabels();
                return true;
            }
            if (SamosborMusicMod.openMenuKey != null && SamosborMusicMod.openMenuKey.matches(event)) {
                onClose();
                return true;
            }
        }
        return false;
    }

    @Override
    public void onFilesDrop(List<Path> paths) {
        int imported = SongLibrary.importFiles(paths);
        if (imported > 0) {
            refreshFilteredSongs();
            MusicPlaybackEngine.INSTANCE.setTransientStatus("Импортировано: " + imported, 2500L);
        }
    }

    private String trim(String text, int maxW) {
        if (text == null) {
            return "";
        }
        if (font.width(text) <= maxW) {
            return text;
        }
        StringBuilder sb = new StringBuilder();
        int limit = Math.max(0, maxW - font.width("..."));
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (font.width(sb.toString() + c) > limit) {
                break;
            }
            sb.append(c);
        }
        return sb + "...";
    }
}
