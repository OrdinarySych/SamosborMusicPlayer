package ru.samosbor.music;

import eu.asangarin.arikeys.AriKey;
import eu.asangarin.arikeys.AriKeys;
import eu.asangarin.arikeys.AriKeysPlatform;
import eu.asangarin.arikeys.util.network.KeyPressData;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Soft-dependency bridge to AriKeys (arikeys-fabric-2.6).
 * All send operations MUST be executed on Minecraft's main client thread.
 */
public final class AriKeysBridge {
    private static final Logger LOGGER = LoggerFactory.getLogger(SamosborMusicMod.MOD_ID);
    private static final boolean LOADED = FabricLoader.getInstance().isModLoaded("arikeys");

    private static final Map<Integer, Identifier> STEP_TO_ID = new HashMap<>();
    private static final Set<Integer> PRESSED_STEPS = new HashSet<>();
    private static long lastRefreshMs = 0L;

    private AriKeysBridge() {
    }

    public static boolean isModLoaded() {
        return LOADED;
    }

    public static synchronized void refresh(boolean force) {
        if (!LOADED) {
            STEP_TO_ID.clear();
            return;
        }
        long now = System.currentTimeMillis();
        if (!force && !STEP_TO_ID.isEmpty() && now - lastRefreshMs < 2000L) {
            return;
        }
        lastRefreshMs = now;
        try {
            STEP_TO_ID.clear();
            Collection<AriKey> keys = AriKeys.getKeybinds();
            if (keys == null) {
                return;
            }
            for (AriKey key : keys) {
                if (key == null || key.getId() == null) {
                    continue;
                }
                int step = NoteNames.normalizeNoteName(key.getName());
                if (step < 0) {
                    step = NoteNames.normalizeNoteName(key.getId().getPath());
                }
                if (step >= NoteNames.MIN_STEP && step <= NoteNames.MAX_STEP) {
                    STEP_TO_ID.putIfAbsent(step, key.getId());
                }
            }
        } catch (Throwable t) {
            LOGGER.warn("Failed to read AriKeys keybinds", t);
        }
    }

    public static synchronized int getMappedCount() {
        refresh(false);
        return STEP_TO_ID.size();
    }

    public static synchronized String formatDebugReport() {
        if (!LOADED) {
            return "AriKeys: НЕ УСТАНОВЛЕН";
        }
        refresh(true);
        StringBuilder sb = new StringBuilder();
        sb.append("AriKeys: найдено ").append(STEP_TO_ID.size()).append("/25 нот");
        int total = 0;
        try {
            Collection<AriKey> keys = AriKeys.getKeybinds();
            total = keys != null ? keys.size() : 0;
            sb.append(" (всего биндов от сервера: ").append(total).append(")");
            for (int i = 0; i < NoteNames.NOTE_COUNT; i++) {
                Identifier id = STEP_TO_ID.get(i);
                if (id == null) {
                    sb.append("\n  [НЕТ] ").append(NoteNames.stepName(i));
                }
            }
            if (STEP_TO_ID.isEmpty() && total > 0) {
                sb.append("\nПримеры биндов:");
                int shown = 0;
                for (AriKey k : keys) {
                    sb.append("\n  ").append(k.getId()).append(" name='").append(k.getName()).append("' cat='").append(k.getCategory()).append("'");
                    if (++shown >= 10) {
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            sb.append("\nОшибка: ").append(t.getMessage());
        }
        return sb.toString();
    }

    public static synchronized boolean pressNote(int step) {
        if (!LOADED || step < NoteNames.MIN_STEP || step > NoteNames.MAX_STEP) {
            return false;
        }
        refresh(false);
        Identifier id = STEP_TO_ID.get(step);
        if (id == null) {
            return false;
        }
        try {
            AriKeysPlatform.sendKey(new KeyPressData(id, false));
            PRESSED_STEPS.add(step);
            return true;
        } catch (Throwable t) {
            LOGGER.warn("Failed to send AriKeys press for step {}", step, t);
            return false;
        }
    }

    public static synchronized boolean releaseNote(int step) {
        if (!LOADED || step < NoteNames.MIN_STEP || step > NoteNames.MAX_STEP) {
            return false;
        }
        PRESSED_STEPS.remove(step);
        Identifier id = STEP_TO_ID.get(step);
        if (id == null) {
            return false;
        }
        try {
            AriKeysPlatform.sendKey(new KeyPressData(id, true));
            return true;
        } catch (Throwable t) {
            LOGGER.warn("Failed to send AriKeys release for step {}", step, t);
            return false;
        }
    }

    public static synchronized void releaseAll() {
        if (!LOADED || PRESSED_STEPS.isEmpty()) {
            PRESSED_STEPS.clear();
            return;
        }
        Integer[] held = PRESSED_STEPS.toArray(new Integer[0]);
        PRESSED_STEPS.clear();
        for (Integer step : held) {
            Identifier id = STEP_TO_ID.get(step);
            if (id != null) {
                try {
                    AriKeysPlatform.sendKey(new KeyPressData(id, true));
                } catch (Throwable t) {
                    LOGGER.warn("Failed to release AriKeys note {}", step, t);
                }
            }
        }
    }

    public static synchronized void clearCache() {
        STEP_TO_ID.clear();
        PRESSED_STEPS.clear();
        lastRefreshMs = 0L;
    }
}
