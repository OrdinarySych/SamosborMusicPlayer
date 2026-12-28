package ru.samosbor.music;

import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;

public final class MusicHudOverlay {
    private MusicHudOverlay() {
    }

    public static void render(GuiGraphicsExtractor gui, DeltaTracker deltaTracker) {
        MusicConfig cfg = MusicConfig.get();
        if (!cfg.showHud) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null || mc.gui == null) {
            return;
        }
        if (mc.gui.screen() instanceof MusicScreen) {
            return;
        }

        MusicPlaybackEngine engine = MusicPlaybackEngine.INSTANCE;
        MusicPlaybackEngine.State state = engine.getState();
        String transientStatus = engine.getTransientStatus();

        if (state == MusicPlaybackEngine.State.STOPPED && transientStatus.isEmpty()) {
            if (cfg.autoDetectLive) {
                LiveSongMatcher.DetectedMatch liveMatch = LiveSongMatcher.INSTANCE.getCurrentMatch();
                if (liveMatch != null) {
                    renderLiveMatchCard(gui, mc.font, liveMatch, cfg.joinLatencyMs);
                }
            }
            return;
        }

        String rawTitle = engine.getHudTitle();
        String partName = engine.getHudPartName();
        if (rawTitle.isEmpty()) {
            return;
        }

        Font font = mc.font;
        int w = 186;
        int h = 44;
        int x = gui.guiWidth() - w - 8;
        int y = 8;

        gui.fill(x, y, x + w, y + h, 0xCC16181C);
        gui.outline(x, y, w, h, state == MusicPlaybackEngine.State.PLAYING ? 0xFF4FB872 : 0xFF555E6B);

        gui.text(font, truncate(font, rawTitle, w - 12), x + 6, y + 5, 0xFFFFFFFF);

        String badge = switch (state) {
            case PLAYING -> "▶";
            case PAUSED -> "⏸";
            case COUNTDOWN_CLOCK, COUNTDOWN_CUE -> String.format("⏱ %.1fс", engine.getCountdownRemainingMs() / 1000.0);
            case WAITING_CHAT_CUE -> "📡 Жду сигнал";
            case STOPPED -> "■";
        };
        String note = engine.getLastNoteLabel();
        String sub = badge + " " + partName + (note.isEmpty() ? "" : "  ♫ " + note);
        int subColor = state == MusicPlaybackEngine.State.PLAYING ? 0xFF8BE8A7 : 0xFFFFD479;
        gui.text(font, truncate(font, sub, w - 12), x + 6, y + 17, subColor);

        long pos = engine.getPositionMs();
        long dur = Math.max(1L, engine.getDurationMs());
        int barX = x + 6;
        int barY = y + 32;
        int barW = w - 12;
        int barH = 5;
        gui.fill(barX, barY, barX + barW, barY + barH, 0xFF2B3038);
        int fillW = (int) Math.round(barW * Math.min(1.0, (double) pos / dur));
        if (fillW > 0) {
            gui.fill(barX, barY, barX + fillW, barY + barH, 0xFF4FB872);
        }
    }

    private static void renderLiveMatchCard(
            GuiGraphicsExtractor gui,
            Font font,
            LiveSongMatcher.DetectedMatch match,
            int joinLatencyMs
    ) {
        int w = 186;
        int h = 42;
        int x = gui.guiWidth() - w - 8;
        int y = 8;
        gui.fill(x, y, x + w, y + h, 0xCC16181C);
        gui.outline(x, y, w, h, 0xFF4C8EDB);

        long livePos = match.livePositionMs(System.currentTimeMillis(), joinLatencyMs);
        String header = "♫ Рядом играют (" + SongData.formatTime(livePos) + ")";
        gui.text(font, truncate(font, header, w - 12), x + 6, y + 5, 0xFF7CC4FF);
        gui.text(font, truncate(font, match.song().title, w - 12), x + 6, y + 17, 0xFFFFFFFF);

        String keyHint = (SamosborMusicMod.joinLiveKey != null && !SamosborMusicMod.joinLiveKey.isUnbound())
                ? "[" + SamosborMusicMod.joinLiveKey.getTranslatedKeyMessage().getString() + "] Подхватить"
                : "[;] → Присоединиться";
        gui.text(font, truncate(font, keyHint, w - 12), x + 6, y + 29, 0xFFFFD479);
    }

    private static String truncate(Font font, String text, int maxWidth) {
        if (text == null) {
            return "";
        }
        if (font.width(text) <= maxWidth) {
            return text;
        }
        String suffix = "...";
        int limit = maxWidth - font.width(suffix);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (font.width(sb.toString() + c) > limit) {
                break;
            }
            sb.append(c);
        }
        return sb + suffix;
    }
}
