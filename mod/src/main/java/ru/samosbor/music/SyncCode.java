package ru.samosbor.music;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Compact clipboard/Discord drop-in sync code:
 * [SM1|<8-hex-hash>|<posMs>|<epochMs>|<speedPct>|<transpose>]
 */
public final class SyncCode {
    private static final Pattern CODE_PATTERN = Pattern.compile(
            "\\[SM1\\|([0-9a-fA-F]{8})\\|(\\d+)\\|(\\d+)\\|(\\d+)\\|(-?\\d+)\\]"
    );

    public record ParsedCode(String songHash, long posMs, long epochMs, double speed, int transpose) {
    }

    private SyncCode() {
    }

    public static String songHash(SongData song) {
        String key = (song != null && song.title != null ? song.title : "").trim().toLowerCase(Locale.ROOT);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(8);
            for (int i = 0; i < 4; i++) {
                sb.append(String.format("%02x", digest[i] & 0xFF));
            }
            return sb.toString();
        } catch (Exception e) {
            return String.format("%08x", key.hashCode());
        }
    }

    public static String encode(SongData song, long posMs, long epochMs, double speed, int transpose) {
        int speedPct = (int) Math.round(Math.max(0.5, Math.min(1.5, speed)) * 100.0);
        int tr = Math.max(-12, Math.min(12, transpose));
        long clampedPos = Math.max(0L, posMs);
        return String.format(Locale.ROOT, "[SM1|%s|%d|%d|%d|%d]", songHash(song), clampedPos, epochMs, speedPct, tr);
    }

    public static ParsedCode parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        Matcher m = CODE_PATTERN.matcher(raw);
        if (!m.find()) {
            return null;
        }
        try {
            String hash = m.group(1).toLowerCase(Locale.ROOT);
            long posMs = Math.max(0L, Long.parseLong(m.group(2)));
            long epochMs = Long.parseLong(m.group(3));
            double speed = Math.max(0.5, Math.min(1.5, Integer.parseInt(m.group(4)) / 100.0));
            int transpose = Math.max(-12, Math.min(12, Integer.parseInt(m.group(5))));
            return new ParsedCode(hash, posMs, epochMs, speed, transpose);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static long computeLivePosMs(ParsedCode code, long nowEpochMs, int latencyCompMs) {
        long elapsed = Math.max(0L, nowEpochMs - code.epochMs());
        return code.posMs() + Math.round(elapsed * code.speed()) + latencyCompMs;
    }

    public static SongData findMatchingSong(List<SongData> songs, String songHash) {
        if (songs == null || songHash == null || songHash.isBlank()) {
            return null;
        }
        for (SongData s : songs) {
            if (songHash.equalsIgnoreCase(songHash(s))) {
                return s;
            }
        }
        return null;
    }
}
