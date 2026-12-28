package ru.samosbor.music;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public final class MusicConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger(SamosborMusicMod.MOD_ID);
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    public double speed = 1.0;
    public int transpose = 0;
    public boolean loop = false;
    public String playMode = "once"; // "once", "loop", "next"
    public boolean requireInstrument = true;
    public boolean closeOnPlay = false;
    public boolean showHud = true;
    public boolean autoDetectLive = true;
    public boolean autoSwitchPart = true;
    public int syncIntervalSec = 5;
    public String chatSyncCue = "♫ Старт!";
    public int chatSyncDelayMs = 3000;
    public int joinLatencyMs = 60;
    public int maxNotesPerBurst = 4;
    public String lastSongFile = "";
    public String lastPartId = "";
    public List<String> favorites = new ArrayList<>();

    private static MusicConfig instance = new MusicConfig();

    public static MusicConfig get() {
        return instance;
    }

    public static Path getBaseDir() {
        return FabricLoader.getInstance().getConfigDir().resolve("samosbor-music");
    }

    public static Path getSongsDir() {
        return getBaseDir().resolve("songs");
    }

    public static Path getConfigFile() {
        return getBaseDir().resolve("config.json");
    }

    public static void load() {
        try {
            Files.createDirectories(getSongsDir());
            Path cfg = getConfigFile();
            if (Files.isRegularFile(cfg)) {
                String json = Files.readString(cfg, StandardCharsets.UTF_8);
                MusicConfig parsed = GSON.fromJson(json, MusicConfig.class);
                if (parsed != null) {
                    parsed.clamp();
                    instance = parsed;
                    return;
                }
            }
            instance = new MusicConfig();
            save();
        } catch (Throwable t) {
            LOGGER.warn("Failed to load config, using defaults", t);
            instance = new MusicConfig();
        }
    }

    public static void save() {
        try {
            instance.clamp();
            Files.createDirectories(getBaseDir());
            Files.writeString(getConfigFile(), GSON.toJson(instance), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            LOGGER.warn("Failed to save config", t);
        }
    }

    public boolean isFavorite(String fileName) {
        if (fileName == null || fileName.isBlank() || favorites == null) {
            return false;
        }
        for (String f : favorites) {
            if (fileName.equalsIgnoreCase(f)) {
                return true;
            }
        }
        return false;
    }

    public boolean toggleFavorite(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return false;
        }
        if (favorites == null) {
            favorites = new ArrayList<>();
        }
        for (int i = 0; i < favorites.size(); i++) {
            if (fileName.equalsIgnoreCase(favorites.get(i))) {
                favorites.remove(i);
                save();
                return false;
            }
        }
        favorites.add(fileName);
        save();
        return true;
    }

    public void removeFavorite(String fileName) {
        if (fileName == null || favorites == null) {
            return;
        }
        favorites.removeIf(f -> fileName.equalsIgnoreCase(f));
    }

    public String cyclePlayMode() {
        playMode = switch (playMode) {
            case "once" -> "loop";
            case "loop" -> "next";
            default -> "once";
        };
        loop = "loop".equals(playMode);
        save();
        return playMode;
    }

    public void clamp() {
        speed = Math.max(0.5, Math.min(1.5, Math.round(speed * 20.0) / 20.0));
        transpose = Math.max(-12, Math.min(12, transpose));
        if (playMode == null || playMode.isBlank()) {
            playMode = loop ? "loop" : "once";
        }
        if (!"once".equals(playMode) && !"loop".equals(playMode) && !"next".equals(playMode)) {
            playMode = loop ? "loop" : "once";
        }
        loop = "loop".equals(playMode);
        if (syncIntervalSec != 5 && syncIntervalSec != 10 && syncIntervalSec != 15 && syncIntervalSec != 30) {
            syncIntervalSec = 5;
        }
        if (chatSyncCue == null || chatSyncCue.isBlank()) {
            chatSyncCue = "♫ Старт!";
        }
        chatSyncDelayMs = Math.max(1000, Math.min(10000, chatSyncDelayMs));
        joinLatencyMs = Math.max(0, Math.min(500, joinLatencyMs));
        maxNotesPerBurst = Math.max(1, Math.min(12, maxNotesPerBurst));
        if (lastSongFile == null) {
            lastSongFile = "";
        }
        if (lastPartId == null) {
            lastPartId = "";
        }
        if (favorites == null) {
            favorites = new ArrayList<>();
        }
    }
}
