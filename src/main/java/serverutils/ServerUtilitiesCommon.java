package serverutils;

import static serverutils.ServerUtilitiesConfig.auto_shutdown;
import static serverutils.ServerUtilitiesConfig.backups;
import static serverutils.ServerUtilitiesConfig.motd;
import static serverutils.ServerUtilitiesConfig.ranks;
import static serverutils.ServerUtilitiesConfig.tasks;
import static serverutils.ServerUtilitiesConfig.world;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import javax.annotation.Nullable;

import net.minecraft.server.MinecraftServer;
import net.minecraft.util.IChatComponent;
import net.minecraftforge.common.ForgeChunkManager;
import net.minecraftforge.common.MinecraftForge;

import com.gtnewhorizon.gtnhlib.brigadier.BrigadierApi;
import com.gtnewhorizon.gtnhlib.config.ConfigurationManager;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.Loader;
import cpw.mods.fml.common.event.FMLInitializationEvent;
import cpw.mods.fml.common.event.FMLPostInitializationEvent;
import cpw.mods.fml.common.event.FMLPreInitializationEvent;
import cpw.mods.fml.common.event.FMLServerAboutToStartEvent;
import cpw.mods.fml.common.event.FMLServerStartedEvent;
import cpw.mods.fml.common.event.FMLServerStartingEvent;
import cpw.mods.fml.common.event.FMLServerStoppingEvent;
import serverutils.aurora.Aurora;
import serverutils.aurora.AuroraConfig;
import serverutils.command.ServerUtilitiesCommands;
import serverutils.data.ServerUtilitiesLoadedChunkManager;
import serverutils.events.ServerReloadEvent;
import serverutils.handlers.ServerUtilitiesServerEventHandler;
import serverutils.handlers.TabProfileTracker;
import serverutils.lib.OtherMods;
import serverutils.lib.config.ConfigGroup;
import serverutils.lib.config.IConfigCallback;
import serverutils.lib.data.ForgePlayer;
import serverutils.lib.data.Universe;
import serverutils.lib.net.MessageToClient;
import serverutils.lib.util.ServerUtils;
import serverutils.lib.util.TextVariables;
import serverutils.lib.util.permission.PermissionAPI;
import serverutils.net.ServerUtilitiesNetHandler;
import serverutils.ranks.ICommandWithPermission;
import serverutils.ranks.Rank;
import serverutils.ranks.ServerUtilitiesPermissionHandler;
import serverutils.task.CleanupTask;
import serverutils.task.DecayTask;
import serverutils.task.ShutdownTask;
import serverutils.task.UpdateMOTDTask;
import serverutils.task.backup.BackupCoordinator;
import serverutils.task.backup.BackupRoutine;
import serverutils.task.backup.BackupTask;
import serverutils.task.backup.RetentionRoutine;

public class ServerUtilitiesCommon {

    public static final Map<String, String> KAOMOJIS = new HashMap<>();
    public static final Map<UUID, ServerUtilitiesCommon.EditingConfig> TEMP_SERVER_CONFIG = new HashMap<>();
    private static final Map<String, Function<ForgePlayer, IChatComponent>> CHAT_FORMATTING_SUBSTITUTES = new HashMap<>();

    @Nullable
    private static UpdateMOTDTask updateMotDTask;

    public static Function<String, IChatComponent> chatFormattingSubstituteFunction(ForgePlayer player) {
        return s -> {
            Function<ForgePlayer, IChatComponent> sub = CHAT_FORMATTING_SUBSTITUTES.get(s);
            return sub == null ? null : sub.apply(player);
        };
    }

    public static class EditingConfig {

        public final ConfigGroup group;
        public final IConfigCallback callback;

        public EditingConfig(ConfigGroup g, IConfigCallback c) {
            group = g;
            callback = c;
        }
    }

    public void preInit(FMLPreInitializationEvent event) {
        OtherMods.init();
        if (ranks.enabled) {
            PermissionAPI.setPermissionHandler(ServerUtilitiesPermissionHandler.INSTANCE);
        }

        ServerUtilitiesStats.init();
        ServerUtilitiesNetHandler.init();

        if (!ForgeChunkManager.getConfig().hasCategory(ServerUtilities.MOD_ID)) {
            ForgeChunkManager.getConfig().get(ServerUtilities.MOD_ID, "maximumChunksPerTicket", 1000000).setMinValue(0);
            ForgeChunkManager.getConfig().get(ServerUtilities.MOD_ID, "maximumTicketCount", 1000000).setMinValue(0);
            ForgeChunkManager.getConfig().save();
        }

        ForgeChunkManager
                .setForcedChunkLoadingCallback(ServerUtilities.INST, ServerUtilitiesLoadedChunkManager.INSTANCE);

        KAOMOJIS.put("shrug", "\u00AF\\_(\u30C4)_/\u00AF");
        KAOMOJIS.put("tableflip", "(\u256F\u00B0\u25A1\u00B0)\u256F \uFE35 \u253B\u2501\u253B");
        KAOMOJIS.put("unflip", "\u252C\u2500\u252C\u30CE( \u309C-\u309C\u30CE)");
    }

    public void init(FMLInitializationEvent event) {
        ServerUtilitiesRegistry.registerDefaults();
        ServerUtilitiesPermissions.init();
        CHAT_FORMATTING_SUBSTITUTES.put("name", ForgePlayer::getDisplayName);
        CHAT_FORMATTING_SUBSTITUTES.put("team", player -> player.team.getTitle());
    }

    public void postInit(FMLPostInitializationEvent event) {
        if ((Loader.isModLoaded("FTBU") || Loader.isModLoaded("FTBL")) && event.getSide().isServer()) {
            throw new RuntimeException("FTBU/FTBL Detected, please remove them and start again.");
        }
    }

    public void onServerAboutToStart(FMLServerAboutToStartEvent event) {
        ServerUtilitiesServerEventHandler.clearServerTasks();
        BackupRoutine.clearDeferredUnloads();
        // Request for any in-progress backups to stop, but only perform deletion IF we confirmed everything was stopped
        // successfully including previous runs from other worlds
        if (BackupCoordinator.stop()) {
            RetentionRoutine.deleteAbandonedArchives(BackupRoutine.getDefaultBackupFolder());
            BackupRoutine.deleteAbandonedTempFolders();
        }
        // Start cleanup with the server, so background scans cannot race the title-screen restore GUI.
        BackupCoordinator.execute(RetentionRoutine.fromConfig(), RetentionRoutine::prune).exceptionally(t -> {
            ServerUtilities.LOGGER.error("Retention prune failed", t);
            return null;
        });

        Universe.onServerAboutToStart(event);
        MinecraftForge.EVENT_BUS.register(Universe.get());
        FMLCommonHandler.instance().bus().register(Universe.get());
    }

    public void onServerStarting(FMLServerStartingEvent event) {
        MinecraftServer server = event.getServer();
        ServerUtilitiesCommands.registerCommands(event);
        // -- Initial MOTD setup
        if (server != null && server.isDedicatedServer()) {
            updateMotDTask = new UpdateMOTDTask();
        }
        if (AuroraConfig.general.enable && server != null) {
            Aurora.start(server);
        }
    }

    public void onServerStarted(FMLServerStartedEvent event) {
        Universe.onServerStarted(event);
        TextVariables.serverStarted();
        registerTasks();

        if (ranks.enabled && ranks.command_permissions) {
            for (CommandNode<?> node : BrigadierApi.getCommandDispatcher().getRoot().getChildren()) {
                if (node instanceof LiteralCommandNode<?>literalNode) {
                    registerBrigadierCommands(literalNode, (ICommandWithPermission) literalNode, null);
                }
            }
        }
    }

    private static void registerBrigadierCommands(LiteralCommandNode<?> literalNode, ICommandWithPermission cmdPerm,
            @Nullable String parentNode) {
        String node = parentNode == null
                ? Rank.NODE_COMMAND + '.' + cmdPerm.serverutilities$getModId() + "." + literalNode.getLiteral()
                : parentNode + "." + literalNode.getLiteral();

        cmdPerm.serverutilities$setPermissionNode(node.toLowerCase());
        cmdPerm.serverUtilities$registerPermissions();

        for (CommandNode<?> child : literalNode.getChildren()) {
            if (child instanceof LiteralCommandNode<?>childLiteral) {
                registerBrigadierCommands(childLiteral, (ICommandWithPermission) childLiteral, node);
            }
        }
    }

    public void onServerStopping(FMLServerStoppingEvent event) {
        BackupCoordinator.stop();
        // If the player leaves a single player world, make sure backups are resumed when they join (possibly a
        // different) one
        BackupTask.resumeBackups();
        BackupTask.cancelWaiting();
        // Save the universe since onServerStopping clears the instance variable
        Universe oldUniverse = Universe.get();
        Universe.onServerStopping(event);
        Aurora.stop();
        MinecraftForge.EVENT_BUS.unregister(oldUniverse);
        FMLCommonHandler.instance().bus().unregister(oldUniverse);
        ServerUtilitiesServerEventHandler.clearServerTasks();
        TabProfileTracker.clear();
    }

    public void registerTasks() {
        Universe universe = Universe.get();
        universe.scheduleTask(new DecayTask(), world.chunk_claiming);
        universe.scheduleTask(new CleanupTask(), tasks.cleanup.enabled);
        if (backups.enable_backups) {
            try {
                universe.scheduleTask(new BackupTask(universe));
            } catch (IllegalArgumentException ex) {
                ServerUtilities.LOGGER.error(
                        "Automatic backups disabled: invalid backup_timer '{}': {}",
                        backups.backup_timer,
                        ex.getMessage());
            }
        }
        if (updateMotDTask != null) {
            universe.scheduleTask(updateMotDTask, motd.enabled);
        }
        if (auto_shutdown.enabled && auto_shutdown.times.length > 0
                && (auto_shutdown.enabled_singleplayer || universe.server.isDedicatedServer())) {
            universe.scheduleTask(new ShutdownTask());
        }
    }

    static boolean onReload(ServerReloadEvent event) {
        if (event.getUniverse() != null) {
            ServerUtilitiesLeaderboards.loadLeaderboards();

            if (event.getType().command()) {
                if (ServerUtilitiesConfig.login.enable_motd) {
                    ConfigurationManager.reloadConfig(ServerUtilitiesConfig.class, "login_motd");
                    ServerUtilitiesConfig.login.motdComponents = null;
                }

                if (ServerUtilitiesConfig.motd.enabled) {
                    ConfigurationManager.reloadConfig(ServerUtilitiesConfig.class, "server_motd");
                    if (updateMotDTask != null) {
                        updateMotDTask.onConfigReload();
                    }
                }
            }
        }
        return true;
    }

    public void handleClientMessage(MessageToClient message) {}

    public long getWorldTime() {
        return ServerUtils.getServerWorld().getTotalWorldTime();
    }
}
