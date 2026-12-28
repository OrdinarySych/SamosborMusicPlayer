package ru.samosbor.music;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class SamosborMusicMod implements ClientModInitializer {
    public static final String MOD_ID = "samosbor_music";
    private static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    public static KeyMapping openMenuKey;
    public static KeyMapping togglePlayKey;
    public static KeyMapping stopKey;
    public static KeyMapping syncStartKey;
    public static KeyMapping joinLiveKey;

    @Override
    public void onInitializeClient() {
        MusicConfig.load();
        SongLibrary.reloadAsync(null, null);

        KeyMapping.Category category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath(MOD_ID, "category"));
        openMenuKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.samosbor_music.open_menu",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_SEMICOLON,
                category
        ));
        togglePlayKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.samosbor_music.toggle_play",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_APOSTROPHE,
                category
        ));
        stopKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.samosbor_music.stop",
                InputConstants.Type.KEYBOARD,
                InputConstants.UNKNOWN.getValue(),
                category
        ));
        syncStartKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.samosbor_music.sync_start",
                InputConstants.Type.KEYBOARD,
                InputConstants.UNKNOWN.getValue(),
                category
        ));
        joinLiveKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.samosbor_music.join_live",
                InputConstants.Type.KEYBOARD,
                InputConstants.UNKNOWN.getValue(),
                category
        ));

        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath(MOD_ID, "hud"), MusicHudOverlay::render);

        ClientLifecycleEvents.CLIENT_STARTED.register(client -> {
            if (client != null && client.getSoundManager() != null) {
                client.getSoundManager().addListener(LiveSongMatcher.INSTANCE);
            }
        });
        ClientTickEvents.END_CLIENT_TICK.register(this::onEndTick);
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> MusicPlaybackEngine.INSTANCE.onDisconnect(client));
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> {
            MusicPlaybackEngine.INSTANCE.shutdown();
            LiveSongMatcher.INSTANCE.shutdown();
            SongLibrary.shutdown();
        });

        ClientReceiveMessageEvents.CHAT.register((message, signedMessage, sender, params, timestamp) -> {
            if (message != null) {
                MusicPlaybackEngine.INSTANCE.onIncomingChatMessage(message.getString());
            }
        });
        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            if (!overlay && message != null) {
                MusicPlaybackEngine.INSTANCE.onIncomingChatMessage(message.getString());
            }
        });

        registerCommands();
        LOGGER.info("Samosbor Music Player initialized (AriKeys loaded={})", AriKeysBridge.isModLoaded());
    }

    private void onEndTick(Minecraft mc) {
        if (mc == null) {
            return;
        }
        if (mc.gui != null && mc.gui.screen() == null) {
            while (openMenuKey.consumeClick()) {
                mc.gui.setScreen(new MusicScreen());
            }
            while (togglePlayKey.consumeClick()) {
                MusicPlaybackEngine.INSTANCE.togglePlayPause(mc);
            }
            while (stopKey.consumeClick()) {
                MusicPlaybackEngine.INSTANCE.stop(mc);
            }
            while (syncStartKey.consumeClick()) {
                MusicPlaybackEngine.INSTANCE.startClockSync(mc, MusicConfig.get().syncIntervalSec);
            }
            while (joinLiveKey.consumeClick()) {
                MusicPlaybackEngine.INSTANCE.joinLiveMatch(mc, LiveSongMatcher.INSTANCE.getCurrentMatch());
            }
        }
        LiveSongMatcher.INSTANCE.tick(mc);
        MusicPlaybackEngine.INSTANCE.onClientTick(mc);
    }

    private void registerCommands() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                dispatcher.register(ClientCommands.literal("smusic")
                        .executes(ctx -> {
                            Minecraft mc = ctx.getSource().getClient();
                            mc.execute(() -> mc.gui.setScreen(new MusicScreen()));
                            return 1;
                        })
                        .then(ClientCommands.literal("reload").executes(ctx -> {
                            int count = SongLibrary.reload();
                            AriKeysBridge.refresh(true);
                            ctx.getSource().sendFeedback(Component.literal("§a[Музыка] Загружено песен: " + count));
                            return count;
                        }))
                        .then(ClientCommands.literal("list").executes(ctx -> {
                            var songs = SongLibrary.getSongs();
                            ctx.getSource().sendFeedback(Component.literal("§b[Музыка] Песен: " + songs.size()));
                            for (SongData s : songs) {
                                ctx.getSource().sendFeedback(Component.literal("  • " + s.title + " (" + s.parts.size() + " парт.)"));
                            }
                            return songs.size();
                        }))
                        .then(ClientCommands.literal("stop").executes(ctx -> {
                            MusicPlaybackEngine.INSTANCE.stop(ctx.getSource().getClient());
                            ctx.getSource().sendFeedback(Component.literal("§e[Музыка] Остановлено."));
                            return 1;
                        }))
                        .then(ClientCommands.literal("next").executes(ctx -> {
                            boolean ok = MusicPlaybackEngine.INSTANCE.playNextSong(ctx.getSource().getClient());
                            return ok ? 1 : 0;
                        }))
                        .then(ClientCommands.literal("autodetect").executes(ctx -> {
                            MusicConfig cfg = MusicConfig.get();
                            cfg.autoDetectLive = !cfg.autoDetectLive;
                            MusicConfig.save();
                            if (!cfg.autoDetectLive) {
                                LiveSongMatcher.INSTANCE.clear();
                            }
                            ctx.getSource().sendFeedback(Component.literal(
                                    "§b[Музыка] Автопоиск рядом: " + (cfg.autoDetectLive ? "§aВКЛ" : "§cВЫКЛ")
                            ));
                            return 1;
                        }))
                        .then(ClientCommands.literal("autoswitch").executes(ctx -> {
                            MusicConfig cfg = MusicConfig.get();
                            cfg.autoSwitchPart = !cfg.autoSwitchPart;
                            MusicConfig.save();
                            ctx.getSource().sendFeedback(Component.literal(
                                    "§b[Музыка] Автовыбор партии по инструменту: " + (cfg.autoSwitchPart ? "§aВКЛ" : "§cВЫКЛ")
                            ));
                            return 1;
                        }))
                        .then(ClientCommands.literal("sync")
                                .executes(ctx -> {
                                    MusicPlaybackEngine.INSTANCE.startClockSync(ctx.getSource().getClient(), MusicConfig.get().syncIntervalSec);
                                    return 1;
                                })
                                .then(ClientCommands.argument("seconds", IntegerArgumentType.integer(5, 30))
                                        .executes(ctx -> {
                                            int sec = IntegerArgumentType.getInteger(ctx, "seconds");
                                            MusicPlaybackEngine.INSTANCE.startClockSync(ctx.getSource().getClient(), sec);
                                            return 1;
                                        })))
                        .then(ClientCommands.literal("cue").executes(ctx -> {
                            MusicPlaybackEngine.INSTANCE.triggerChatCue(ctx.getSource().getClient());
                            return 1;
                        }))
                        .then(ClientCommands.literal("join").executes(ctx -> {
                            boolean ok = MusicPlaybackEngine.INSTANCE.joinLiveMatch(
                                    ctx.getSource().getClient(), LiveSongMatcher.INSTANCE.getCurrentMatch());
                            return ok ? 1 : 0;
                        }))
                        .then(ClientCommands.literal("code").executes(ctx -> {
                            String code = MusicPlaybackEngine.INSTANCE.copySyncCode(ctx.getSource().getClient());
                            return code != null ? 1 : 0;
                        }))
                        .then(ClientCommands.literal("paste").executes(ctx -> {
                            boolean ok = MusicPlaybackEngine.INSTANCE.joinFromClipboard(ctx.getSource().getClient());
                            return ok ? 1 : 0;
                        }))
                        .then(ClientCommands.literal("nudge")
                                .then(ClientCommands.argument("ms", IntegerArgumentType.integer(-2000, 2000))
                                        .executes(ctx -> {
                                            int ms = IntegerArgumentType.getInteger(ctx, "ms");
                                            MusicPlaybackEngine.INSTANCE.nudgeMs(ms);
                                            ctx.getSource().sendFeedback(Component.literal("§a[Музыка] Сдвиг: " + (ms >= 0 ? "+" : "") + ms + " мс"));
                                            return 1;
                                        })))
                        .then(ClientCommands.literal("play")
                                .executes(ctx -> {
                                    MusicPlaybackEngine.INSTANCE.play(ctx.getSource().getClient());
                                    return 1;
                                })
                                .then(ClientCommands.argument("song", StringArgumentType.greedyString())
                                        .executes(ctx -> {
                                            String query = StringArgumentType.getString(ctx, "song");
                                            SongData song = SongLibrary.findByQuery(query);
                                            if (song == null) {
                                                ctx.getSource().sendFeedback(Component.literal("§c[Музыка] Песня не найдена: " + query));
                                                return 0;
                                            }
                                            Minecraft mc = ctx.getSource().getClient();
                                            String held = mc.player != null ? NoteNames.detectInstrument(mc.player.getMainHandItem()) : null;
                                            SongData.PartData curPart = MusicPlaybackEngine.INSTANCE.getCurrentPart();
                                            String prefId = curPart != null ? curPart.id : MusicConfig.get().lastPartId;
                                            SongData.PartData chosen = MusicPlaybackEngine.pickPartForSong(
                                                    song, held, prefId, MusicConfig.get().autoSwitchPart);
                                            MusicPlaybackEngine.INSTANCE.selectSongAndPart(song, chosen);
                                            MusicPlaybackEngine.INSTANCE.play(mc);
                                            return 1;
                                        })))
                        .then(ClientCommands.literal("debug").executes(ctx -> {
                            String report = AriKeysBridge.formatDebugReport();
                            for (String line : report.split("\n")) {
                                ctx.getSource().sendFeedback(Component.literal(line));
                            }
                            return 1;
                        })))
        );
    }
}
