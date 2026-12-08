package serverutils.mixin;

import static serverutils.ServerUtilitiesConfig.*;
import static serverutils.mixin.TargetedMod.RANDOMTHINGS;

import org.jetbrains.annotations.NotNull;

import com.gtnewhorizon.gtnhmixins.builders.IMixins;
import com.gtnewhorizon.gtnhmixins.builders.MixinBuilder;

public enum Mixins implements IMixins {

    // spotless:off
    BACKUP_SHUTDOWN(new MixinBuilder()
            .setPhase(Phase.EARLY)
            .addCommonMixins("minecraft.MixinMinecraftServer_BackupShutdown")),
    BACKUP_SAVE_FREEZE(new MixinBuilder("Keeps mods from saving world data directly while a backup has saving suspended")
            .setPhase(Phase.EARLY)
            .addCommonMixins("minecraft.MixinMapStorage_BackupFreeze")),
    BACKUP_AFTER_AUTOSAVE(new MixinBuilder("Starts scheduled backups right after an autosave instead of saving the worlds again")
            .setPhase(Phase.EARLY)
            .addCommonMixins("minecraft.MixinMinecraftServer_BackupAfterAutosave")),
    BACKUP_DEFER_UNLOAD(new MixinBuilder("Holds dimension unloads until a running backup ends, since unloading then skips the save")
            .setPhase(Phase.EARLY)
            .addCommonMixins("forge.MixinDimensionManager_BackupDeferUnload")),
    BACKUP_PLAYER_FILES(new MixinBuilder("Copies a player's files for a running backup before they are saved")
            .setPhase(Phase.EARLY).addCommonMixins(
                    "minecraft.MixinSaveHandler_BackupPlayerFiles",
                    "minecraft.MixinServerConfigurationManager_BackupPlayerFiles")),
    BACKUP_NEI_PLAYER_FILES(new MixinBuilder("Copies a player's NEI file for a running backup before NEI saves it")
            .setPhase(Phase.LATE)
            .addRequiredMod(TargetedMod.NEI)
            .addCommonMixins("nei.MixinPlayerSave_BackupPlayerFiles")),
    COMMAND_PERMISSIONS(new MixinBuilder()
            .setPhase(Phase.EARLY)
            .setApplyIf(() -> ranks.enabled && ranks.command_permissions)
            .addCommonMixins(
                    "minecraft.MixinCommandBase",
                    "minecraft.MixinCommandHandler",
                    "minecraft.MixinICommand")),
    REPLACE_TAB_NAMES(new MixinBuilder()
            .setPhase(Phase.EARLY)
            .setApplyIf(() -> !mixins.modernTabOverlay)
            .addClientMixins("forge.MixinGuiIngameForge")),
    VANILLA_TP_BACK_COMPAT(new MixinBuilder("/back compat for the vanilla /tp")
            .setPhase(Phase.EARLY)
            .setApplyIf(() -> commands.back)
            .addCommonMixins("minecraft.MixinCommandTeleport")),
    VANISH_COMMAND(new MixinBuilder()
            .setPhase(Phase.EARLY)
            .setApplyIf(() -> commands.vanish)
            .addServerMixins(
                    "minecraft.vanish.MixinServerConfigurationManager",
                    "minecraft.vanish.MixinMinecraftServer",
                    "minecraft.vanish.MixinEntityTrackerEntry",
                    "minecraft.vanish.MixinNetHandlerPlayServer",
                    "minecraft.vanish.MixinCommandListPlayers",
                    "minecraft.vanish.MixinEntityPlayer",
                    "minecraft.vanish.MixinEntityPlayerMP",
                    "minecraft.vanish.MixinWorld",
                    "minecraft.vanish.MixinItemInWorldManager")),
    HIDE_VANISHED_FROM_DETECTOR(new MixinBuilder("Hide vanished players from the RandomThings online detector")
            .addRequiredMod(RANDOMTHINGS)
            .setPhase(Phase.LATE)
            .setApplyIf(() -> commands.vanish)
            .addServerMixins("randomthings.MixinWorldUtils")),
    PAUSE_WHEN_EMPTY(new MixinBuilder("Pauses the server when empty after X seconds; Servers Only")
            .setPhase(Phase.EARLY)
            .addServerMixins(
                    "minecraft.MixinMinecraftServer_PauseWhenEmpty",
                    "minecraft.MixinDedicatedServer_PauseWhenEmpty")
            .addExcludedMod(TargetedMod.ULTRAMINE)
            .setApplyIf(() -> general.enable_pause_when_empty_property)),
    MAX_TICK_TIME(new MixinBuilder()
            .setPhase(Phase.EARLY)
            .addServerMixins("minecraft.MixinDedicatedServer_MaxTickTime", "minecraft.MixinMinecraftServer_MaxTickTime")
            .addExcludedMod(TargetedMod.ULTRAMINE)
            .setApplyIf(() -> general.enable_max_tick_time_property)),
    PLAYERS_SLEEPING_PERCENTAGE(new MixinBuilder()
            .setPhase(Phase.EARLY)
            .setApplyIf(() -> world.enable_player_sleeping_percentage)
            .addCommonMixins("minecraft.MixinWorldServer_SleepPercentage")),
    CANCEL_VAMPIRE_WAKEUP_EVENT(new MixinBuilder()
            .setPhase(Phase.LATE)
            .setApplyIf(() -> world.enable_player_sleeping_percentage)
            .addRequiredMod(TargetedMod.WITCHERY)
            // Integrated servers run on the physical client and need this cancellation too.
            .addCommonMixins("witchery.MixinWitchery_CancelWakeUpEvents")),
    DISABLE_ENDERMEN_GRIEFING(new MixinBuilder("Disable Endermen Griefing in Claimed Chunks")
            .setPhase(Phase.EARLY)
            .setApplyIf(() -> mixins.endermen)
            .addCommonMixins("minecraft.MixinEndermanGriefing")),
    BYPASS_PLAYER_LIMIT(new MixinBuilder("Adds permission for bypassing player limit")
            .setPhase(Phase.EARLY)
            .setApplyIf(() -> mixins.bypassPlayerLimit)
            .addCommonMixins("minecraft.MixinNetHandlerLoginServer")),
    TOGGLE_CHEATS(new MixinBuilder("Helper method for toggling cheats in the world selection menu")
            .setPhase(Phase.EARLY)
            .setApplyIf(() -> general.enable_toggle_cheats_button)
            .addClientMixins("minecraft.AccessorSaveFormatComparator")),
    FARMLAND_TRAMPLING_PROTECTION(new MixinBuilder("Make grief protection apply to farmland trampling")
            .setPhase(Phase.EARLY)
            .setApplyIf(() -> mixins.farmlandTramplingProtection)
            .addCommonMixins("minecraft.MixinBlockFarmland")),
    BRIGADIER_COMMAND_PERMISSIONS(new MixinBuilder("Make command permissions work with Brigadier commands")
            .setPhase(Phase.LATE)
            .setApplyIf(() -> ranks.enabled && ranks.command_permissions)
            .addCommonMixins("brigadier.MixinCommandNode", "brigadier.MixinLiteralCommandNode")),
    MODERN_TAB_OVERLAY(new MixinBuilder("Modern-style player list overlay")
            .setPhase(Phase.EARLY)
            .setApplyIf(() -> mixins.modernTabOverlay)
            .addClientMixins("forge.MixinGuiIngameForge_ModernTab")),
    MAX_PRIORITY_SERVER(new MixinBuilder("Give the server main thread priority over background threads (GC, chunk I/O, Netty)")
            .setPhase(Phase.EARLY)
            .setApplyIf(() -> improved_tick_loop.max_priority_server)
            .addCommonMixins("minecraft.MixinMinecraftServer_MaxPriority")),
    NANOSECOND_CLOCK(new MixinBuilder("Replace ms Thread.sleep loop with ns park/spin and remove vanilla's unconditional 1ms sleep (MC-121196)")
            .setPhase(Phase.EARLY)
            .setApplyIf(() -> improved_tick_loop.nanosecond_clock)
            .addCommonMixins("minecraft.MixinMinecraftServer_NanoClock")),
    ENABLE_TICK_CONSTANTS_MODIFICATION(new MixinBuilder("Allow modification of tick loop-related constants. [Requires nanosecond_clock]")
            .setPhase(Phase.EARLY)
            .setApplyIf(() -> improved_tick_loop.enable_tick_constants_modification && improved_tick_loop.nanosecond_clock)
            .addCommonMixins("minecraft.MixinMinecraftServer_Constants")),
    ;
    // spotless:on

    private final MixinBuilder builder;

    Mixins(MixinBuilder builder) {
        this.builder = builder;
    }

    @NotNull
    @Override
    public MixinBuilder getBuilder() {
        return this.builder;
    }
}
