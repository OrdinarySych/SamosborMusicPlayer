package ru.samosbor.music;

import com.google.gson.Gson;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

public final class SongLibrary {
    private static final Logger LOGGER = LoggerFactory.getLogger(SamosborMusicMod.MOD_ID);
    private static final Gson GSON = new Gson();

    private record CachedEntry(long lastModifiedMs, long fileSize, SongData song) {
    }

    private static final Map<Path, CachedEntry> CACHE = new HashMap<>();
    private static volatile List<SongData> SONGS = List.of();
    private static final AtomicBoolean RELOADING = new AtomicBoolean(false);
    private static final ExecutorService LOADER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "SamosborMusic-Loader");
        t.setDaemon(true);
        return t;
    });

    private SongLibrary() {
    }

    public static List<SongData> getSongs() {
        return SONGS;
    }

    /**
     * Returns songs ordered with favorites first, then alphabetically by title.
     */
    public static List<SongData> getOrderedSongs() {
        List<SongData> snap = SONGS;
        if (snap.isEmpty()) {
            return snap;
        }
        MusicConfig cfg = MusicConfig.get();
        List<SongData> ordered = new ArrayList<>(snap);
        ordered.sort(Comparator
                .comparing((SongData s) -> !cfg.isFavorite(s.fileName))
                .thenComparing(s -> (s.title != null ? s.title : "").toLowerCase(Locale.ROOT)));
        return ordered;
    }

    public static boolean isReloading() {
        return RELOADING.get();
    }

    public static SongData findByFileName(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return null;
        }
        for (SongData s : SONGS) {
            if (fileName.equalsIgnoreCase(s.fileName)) {
                return s;
            }
        }
        return null;
    }

    public static SongData findByQuery(String query) {
        List<SongData> snap = SONGS;
        if (query == null || query.isBlank()) {
            return snap.isEmpty() ? null : snap.get(0);
        }
        String lower = query.toLowerCase(Locale.ROOT);
        for (SongData s : snap) {
            if (s.fileName != null && s.fileName.toLowerCase(Locale.ROOT).equals(lower)) {
                return s;
            }
            if (s.title != null && s.title.toLowerCase(Locale.ROOT).equals(lower)) {
                return s;
            }
        }
        for (SongData s : snap) {
            if ((s.title != null && s.title.toLowerCase(Locale.ROOT).contains(lower))
                    || (s.fileName != null && s.fileName.toLowerCase(Locale.ROOT).contains(lower))) {
                return s;
            }
        }
        return null;
    }

    public static void reloadAsync(Minecraft mc, Runnable onUiDone) {
        if (!RELOADING.compareAndSet(false, true)) {
            return;
        }
        LOADER.execute(() -> {
            try {
                reload();
            } finally {
                RELOADING.set(false);
                if (onUiDone != null) {
                    if (mc != null) {
                        mc.execute(onUiDone);
                    } else {
                        onUiDone.run();
                    }
                }
            }
        });
    }

    public static synchronized int reload() {
        Path dir = MusicConfig.getSongsDir();
        List<SongData> fresh = new ArrayList<>();
        Set<Path> seen = new HashSet<>();
        int parsedCount = 0;

        try {
            Files.createDirectories(dir);
            try (Stream<Path> stream = Files.list(dir)) {
                List<Path> files = stream
                        .filter(Files::isRegularFile)
                        .sorted(Comparator.comparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)))
                        .toList();
                for (Path file : files) {
                    Path norm = file.toAbsolutePath().normalize();
                    String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
                    if (!name.endsWith(".json") && !name.endsWith(".mid") && !name.endsWith(".midi")) {
                        continue;
                    }
                    seen.add(norm);
                    try {
                        long mtime = Files.getLastModifiedTime(file).toMillis();
                        long size = Files.size(file);
                        CachedEntry cached = CACHE.get(norm);
                        SongData loaded;
                        if (cached != null && cached.lastModifiedMs() == mtime && cached.fileSize() == size) {
                            loaded = cached.song();
                        } else {
                            if (name.endsWith(".json")) {
                                loaded = loadJson(file);
                            } else {
                                loaded = DirectMidiLoader.load(file);
                            }
                            parsedCount++;
                            if (loaded != null && !loaded.parts.isEmpty()) {
                                CACHE.put(norm, new CachedEntry(mtime, size, loaded));
                            }
                        }
                        if (loaded != null && !loaded.parts.isEmpty()) {
                            fresh.add(loaded);
                        }
                    } catch (Throwable t) {
                        LOGGER.warn("Failed to load song {}", file.getFileName(), t);
                    }
                }
            }
            CACHE.keySet().retainAll(seen);
        } catch (Throwable t) {
            LOGGER.warn("Failed to scan songs directory {}", dir, t);
        }

        fresh.sort(Comparator.comparing(s -> (s.title != null ? s.title : "").toLowerCase(Locale.ROOT)));
        SONGS = List.copyOf(fresh);
        LOGGER.info("Loaded {} song(s) ({} parsed fresh) from {}", SONGS.size(), parsedCount, dir);
        return SONGS.size();
    }

    public static SongData loadJson(Path file) throws Exception {
        String text = Files.readString(file, StandardCharsets.UTF_8);
        SongData song = GSON.fromJson(text, SongData.class);
        if (song == null) {
            throw new IllegalArgumentException("Empty JSON in " + file.getFileName());
        }
        song.filePath = file;
        song.fileName = file.getFileName().toString();
        song.normalize();
        return song;
    }

    public static synchronized boolean deleteSong(SongData song) {
        if (song == null || song.filePath == null) {
            return false;
        }
        try {
            Path songsDir = MusicConfig.getSongsDir().toAbsolutePath().normalize();
            Path target = song.filePath.toAbsolutePath().normalize();
            if (!target.startsWith(songsDir)) {
                return false;
            }
            Files.deleteIfExists(target);
            CACHE.remove(target);
            MusicConfig.get().removeFavorite(song.fileName);
            MusicConfig.save();

            List<SongData> updated = new ArrayList<>(SONGS);
            updated.remove(song);
            SONGS = List.copyOf(updated);
            return true;
        } catch (Throwable t) {
            LOGGER.warn("Failed to delete song {}", song.fileName, t);
            return false;
        }
    }

    public static synchronized int importFiles(List<Path> paths) {
        if (paths == null || paths.isEmpty()) {
            return 0;
        }
        Path dir = MusicConfig.getSongsDir();
        int imported = 0;
        try {
            Files.createDirectories(dir);
            for (Path p : paths) {
                if (p == null || !Files.isRegularFile(p)) {
                    continue;
                }
                String lower = p.getFileName().toString().toLowerCase(Locale.ROOT);
                if (!lower.endsWith(".json") && !lower.endsWith(".mid") && !lower.endsWith(".midi")) {
                    continue;
                }
                Path dest = dir.resolve(p.getFileName().toString());
                Files.copy(p, dest, StandardCopyOption.REPLACE_EXISTING);
                imported++;
            }
        } catch (Throwable t) {
            LOGGER.warn("Failed to import dropped files", t);
        }
        if (imported > 0) {
            reload();
        }
        return imported;
    }

    public static void shutdown() {
        LOADER.shutdownNow();
    }
}
