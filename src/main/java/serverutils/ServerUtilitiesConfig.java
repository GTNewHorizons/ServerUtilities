package serverutils;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.IChatComponent;
import net.minecraftforge.common.ForgeHooks;
import net.minecraftforge.common.config.Configuration;
import net.minecraftforge.common.config.Property;
import net.minecraftforge.oredict.OreDictionary;

import com.gtnewhorizon.gtnhlib.config.Config;

import cpw.mods.fml.common.registry.GameData;
import serverutils.data.ClaimedChunks;
import serverutils.lib.config.EnumTristate;
import serverutils.lib.item.ItemStackSerializer;
import serverutils.lib.math.Ticks;
import serverutils.lib.util.ServerUtils;
import serverutils.task.backup.BackupDuration;

@Config(modid = ServerUtilities.MOD_ID, category = "", configSubDirectory = "../serverutilities/")
@Config.RequiresWorldRestart
@Config.LangKeyPattern(fullyQualified = true)
public class ServerUtilitiesConfig {

    public static final AutoShutdown auto_shutdown = new AutoShutdown();
    public static final ImprovedTickLoop improved_tick_loop = new ImprovedTickLoop();
    public static final AFK afk = new AFK();
    public static final Chat chat = new Chat();
    public static final Commands commands = new Commands();
    public static final Login login = new Login();
    public static final RanksConfig ranks = new RanksConfig();
    public static final WorldConfig world = new WorldConfig();
    public static final Debugging debugging = new Debugging();
    @Config.LangKey("serverutilities.gui.backup.button")
    public static final Backups backups = new Backups();
    @Config.LangKey("stat.generalButton")
    public static final General general = new General();
    public static final Teams teams = new Teams();
    public static final Tasks tasks = new Tasks();
    public static final Pregen pregen = new Pregen();
    public static final Mixins mixins = new Mixins();
    public static final MOTD motd = new MOTD();
    public static final Transfer transfer = new Transfer();
    public static final Tab tab = new Tab();

    public static void migrateBackupTimer(Configuration config) {
        Property property = config.getCategory("backups").get("backup_timer");
        String previous = property.getString();
        String timer = previous;
        try {
            timer = BackupDuration.normalizeTimer(previous);
        } catch (IllegalArgumentException ex) {
            ServerUtilities.LOGGER.error("Invalid backup_timer '{}': {}", previous, ex.getMessage());
        }
        if (!timer.equals(previous) || property.getType() != Property.Type.STRING) {
            Property migrated = new Property(property.getName(), timer, Property.Type.STRING)
                    .setDefaultValue(property.getDefault()).setLanguageKey(property.getLanguageKey())
                    .setRequiresMcRestart(property.requiresMcRestart())
                    .setRequiresWorldRestart(property.requiresWorldRestart());
            migrated.comment = property.comment;
            config.getCategory("backups").put("backup_timer", migrated);
            config.save();
        }
        backups.backup_timer = timer;
    }

    public static class General {

        @Config.Comment("Merges player profiles, in case player logged in without internet connection/in offline mode server. "
                + "If set to DEFAULT, it will only merge on singleplayer worlds.")
        @Config.DefaultEnum("TRUE")
        public EnumTristate merge_offline_mode_players;

        @Config.Comment({ "Backports 1.20's 'pause-when-empty-seconds' server property", "Default value: 0 (off)" })
        @Config.DefaultBoolean(true)
        public boolean enable_pause_when_empty_property;

        @Config.Comment({
                "'max-tick-time' property introduced with Minecraft 1.8. Stops the server if a game tick is taking too long to process",
                "Default value: 0 (off)" })
        @Config.DefaultBoolean(true)
        public boolean enable_max_tick_time_property;

        @Config.Comment("Adds a button to toggle cheats to the world selection menu.")
        @Config.DefaultBoolean(true)
        public boolean enable_toggle_cheats_button;
    }

    public static class Teams {

        @Config.Comment("Disable teams entirely")
        @Config.DefaultBoolean(false)
        @Config.Sync
        public boolean disable_teams;

        @Config.Comment("Automatically creates a team for player on multiplayer, based on their username and with a random color.")
        @Config.DefaultBoolean(false)
        public boolean autocreate_mp;

        @Config.Comment("Automatically creates (or joins) a team on singleplayer/LAN with ID 'singleplayer'.")
        @Config.DefaultBoolean(true)
        public boolean autocreate_sp;

        @Config.Comment("Disable no team notification entirely.")
        @Config.DefaultBoolean(false)
        public boolean hide_team_notification;

        @Config.Comment("Don't allow other players to break blocks in claimed chunks")
        @Config.DefaultBoolean(true)
        public boolean grief_protection;

        @Config.Comment("Don't allow other players to interact with blocks in claimed chunks")
        @Config.DefaultBoolean(true)
        public boolean interaction_protection;

        @Config.Comment("Forces player chat messages to be prefixed with their team name. Example: [Team] <Player> Message")
        @Config.DefaultBoolean(false)
        public boolean force_team_prefix;
    }

    public static class Debugging {

        @Config.Comment("Enables special debug commands.")
        @Config.DefaultBoolean(false)
        public boolean special_commands;

        @Config.Comment("Print more info.")
        @Config.DefaultBoolean(false)
        public boolean print_more_info;

        @Config.Comment("Print more errors.")
        @Config.DefaultBoolean(false)
        public boolean print_more_errors;

        @Config.Comment("Log incoming and outgoing network messages.")
        @Config.DefaultBoolean(false)
        public boolean log_network;

        @Config.Comment("Log player teleporting.")
        @Config.DefaultBoolean(false)
        public boolean log_teleport;

        @Config.Comment("Log config editing.")
        @Config.DefaultBoolean(false)
        public boolean log_config_editing;

        @Config.Comment("See dev-only sidebar buttons. They probably don't do anything.")
        @Config.DefaultBoolean(false)
        public boolean dev_sidebar_buttons;

        @Config.Comment("See GUI widget bounds when you hold B.")
        @Config.DefaultBoolean(false)
        public boolean gui_widget_bounds;

        @Config.Comment("Log all events that extend EventBase.")
        @Config.DefaultBoolean(false)
        public boolean log_events;

        @Config.Comment("Print a message in console every time a chunk is forced or unforced. Recommended to be off, because spam.")
        @Config.DefaultBoolean(false)
        public boolean log_chunkloading;

        @Config.Comment("""
                Log which files a backup copied up front were written while it ran, and where each write it copied first or held back came from. \
                For finding mods that write world files outside world saves. Without this, the list of files goes to the debug log (fml-server-latest.log) only.""")
        @Config.DefaultBoolean(false)
        public boolean log_backup_writes;
    }

    @Config.RequiresMcRestart
    public static class ImprovedTickLoop {

        @Config.Comment("Give the server main thread priority over background threads (GC, chunk I/O, Netty).")
        @Config.DefaultBoolean(true)
        public boolean max_priority_server;

        @Config.Comment("Replace ms Thread.sleep loop with ns park/spin and remove vanilla's unconditional 1ms sleep (MC-121196)")
        @Config.DefaultBoolean(true)
        public boolean nanosecond_clock;

        @Config.Comment("Allow modification of tick loop-related constants. [Requires nanosecond_clock]")
        @Config.DefaultBoolean(true)
        public boolean enable_tick_constants_modification;

        @Config.Comment("""
                Maximum delay (in ms) storable by a server which measures how far it's running behind the real time. Any delay longer than this will be actively clamped every tick. Set high if you hate the game running slower than the real time.
                WARNING: Extremely high value can make a server to sprint for minutes after a long stall!
                Vanilla default is 2000 ms (2s)""")
        @Config.DefaultInt(2000)
        @Config.RangeInt(min = 0)
        public int max_catch_up_time;

        @Config.Comment("""
                Minimum delay (in ms) at which a server starts to log the overload warning.
                Must be less than or equal to the max_catch_up_time to work. Set higher than it if you want to disable the overload warning.
                Vanilla default is 2000 ms (2s)""")
        @Config.DefaultInt(2000)
        @Config.RangeInt(min = 1)
        public int overload_threshold;

        @Config.Comment("Minimum interval (in ms) at which a server can log the overload warning. Vanilla default is 15000 ms (15s)")
        @Config.DefaultInt(15000)
        @Config.RangeInt(min = 0)
        public int overload_warning_interval;

        @Config.Comment("Small time window (in ns) in which the server will spin instead of parking")
        @Config.DefaultInt(1000000)
        @Config.RangeInt(min = 0)
        public int spin_time_nanos;
    }

    public static class AutoShutdown {

        @Config.Comment("Enables auto-shutdown.")
        @Config.DefaultBoolean(false)
        @Config.LangKey("serverutilities.config.enabled")
        public boolean enabled;

        @Config.Comment("Enables auto-shutdown in singleplayer worlds.")
        @Config.DefaultBoolean(false)
        @Config.LangKey("serverutilities.config.enabled_singleplayer")
        public boolean enabled_singleplayer;

        @Config.Comment("""
                Server will automatically shut down after X hours.
                Time Format: HH:MM. If the system time matches a value, server will shut down.
                It will look for closest value available that is not equal to current time.""")
        @Config.DefaultStringList({ "04:00", "16:00" })
        public String[] times;
    }

    public static class AFK {

        @Config.Comment("Enables afk timer.")
        @Config.DefaultBoolean(true)
        @Config.LangKey("serverutilities.config.enabled")
        public boolean enabled;

        @Config.Comment("Enables afk timer in singleplayer.")
        @Config.DefaultBoolean(true)
        @Config.LangKey("serverutilities.config.enabled_singleplayer")
        public boolean enabled_singleplayer;

        @Config.Comment("After how much time it will display notification to all players.")
        @Config.DefaultString("5m")
        public String notification_timer;

        @Config.Ignore
        private long notificationTimer = -1L;

        public boolean isEnabled(MinecraftServer server) {
            return enabled && (enabled_singleplayer || !server.isSinglePlayer());
        }

        public long getNotificationTimer() {
            if (notificationTimer < 0L) {
                notificationTimer = Ticks.get(notification_timer).millis();
            }

            return notificationTimer;
        }
    }

    public static class Chat {

        @Config.Comment("Adds ~ to player names that have changed nickname to prevent trolling.")
        @Config.DefaultBoolean(false)
        public boolean add_nickname_tilde;

        @Config.Comment("Replaces player names in the TAB screen with the names used in chat.")
        @Config.DefaultBoolean(true)
        public boolean replace_tab_names;
    }

    public static class Commands {

        @Config.DefaultBoolean(true)
        public boolean warp;

        @Config.DefaultBoolean(true)
        public boolean home;

        @Config.DefaultBoolean(true)
        public boolean back;

        @Config.DefaultBoolean(true)
        public boolean spawn;

        @Config.DefaultBoolean(true)
        public boolean inv;

        @Config.DefaultBoolean(true)
        public boolean tpl;

        @Config.DefaultBoolean(true)
        @Config.Sync
        public boolean trash_can;

        @Config.DefaultBoolean(true)
        public boolean chunks;

        @Config.DefaultBoolean(true)
        public boolean kickme;

        @Config.DefaultBoolean(true)
        public boolean ranks;

        @Config.DefaultBoolean(true)
        public boolean heal;

        @Config.DefaultBoolean(true)
        public boolean killall;

        @Config.DefaultBoolean(true)
        public boolean nbtedit;

        @Config.DefaultBoolean(true)
        public boolean fly;

        @Config.DefaultBoolean(true)
        public boolean leaderboard;

        @Config.DefaultBoolean(true)
        public boolean tpa;

        @Config.DefaultBoolean(true)
        public boolean nick;

        @Config.DefaultBoolean(true)
        public boolean mute;

        @Config.DefaultBoolean(true)
        public boolean rtp;

        @Config.DefaultBoolean(true)
        public boolean god;

        @Config.DefaultBoolean(true)
        public boolean rec;

        @Config.DefaultBoolean(true)
        public boolean reload;

        @Config.DefaultBoolean(true)
        public boolean backup;

        @Config.DefaultBoolean(true)
        public boolean dump_chunkloaders;

        @Config.DefaultBoolean(true)
        public boolean dump_permissions;

        @Config.DefaultBoolean(true)
        public boolean dump_stats;

        @Config.DefaultBoolean(true)
        public boolean vanish;

        @Config.DefaultBoolean(true)
        public boolean seek_block;

        @Config.DefaultBoolean(true)
        public boolean pregen;
    }

    public static class Backups {

        @Config.Comment("Enables backups.")
        @Config.DefaultBoolean(true)
        public boolean enable_backups;

        @Config.Comment("""
                Time between backups. Examples: 30m, 1h, 6h, 1d.
                Units: s=seconds, m=minutes, h=hours, d=24 hours, w=7 days. Positive integers only; minimum 1s.
                Values without units are legacy hours, converted and saved with units on startup.
                Legacy hours round up to whole seconds; zero becomes 1s.
                Invalid values prevent automatic backups until corrected; manual backups remain available.""")
        @Config.DefaultString("30m")
        public String backup_timer;

        @Config.Comment("Number of backup files to keep before deleting old ones. Always preserves the latest eligible backup per world. Ignored when retention_policy is nonempty.")
        @Config.DefaultInt(12)
        @Config.RangeInt(min = 1)
        public int backups_to_keep;

        @Config.Comment("""
                Optional age-window retention rules, one maximum-age:sampling-interval per line.
                Example: 1h:all, 1d:30m, 7d:1h, 30d:1d, forever:1w.
                Units: s=seconds, m=minutes, h=hours, d=24 hours, w=7 days. All durations must be positive integers.
                Keeps the newest backup per populated UTC bucket; weeks start Monday. Rules combine regardless of order.
                'all' keeps every backup in the window; 'forever' has no age limit.
                The current bucket's representative may be replaced. Completed forever buckets remain under an unchanged policy.
                Always keeps the latest backup per world. Missing/offline periods are not filled.
                Protected custom backups are kept separately and do not fill time buckets or replace the latest backup.
                Empty = existing count/size retention. Invalid rules disable pruning until corrected.
                This only controls retention; backup_timer still controls how frequently backups are created.
                Use /backup prune preview to inspect the decisions without deleting anything.""")
        @Config.DefaultStringList({})
        public String[] retention_policy;

        @Config.Comment("How much the backup file will be compressed. 0 - uncompressed, 1 - best speed, 9 - smallest file size.")
        @Config.DefaultInt(1)
        @Config.RangeInt(min = 0, max = 9)
        public int compression_level;

        @Config.Comment("Path to backups folder.")
        @Config.DefaultString("./backups/")
        public String backup_folder_path;

        @Config.Comment("List of additional paths to include in backup. Use / as directory separator! Use * as wildcard, and $WORLDNAME for the save name. If specifying a folder, the path should end with \"/**\" to match all subfolders and files. In async mode these paths are read while the server is running, so external writers may change them during backup.")
        @Config.DefaultStringList({ "saves/NEI/global/**", "saves/NEI/local/$WORLDNAME/**" })
        public String[] additional_backup_files;

        @Config.Comment("List of non-region paths to exclude when creating backups - those have priority over additional paths! Region files (.mca) are not excluded. Exclusions do not affect restoring backups. Use / as directory separator! Use * as wildcard, and $WORLDNAME for the save name. If specifying a folder, the path should end with \"/**\" to match all subfolders and files.")
        @Config.DefaultStringList({})
        public String[] excluded_backup_files;

        @Config.Comment("""
                World files the backup reads while it writes the archive, instead of copying them up front while world saving is paused. \
                Meant for files that mods write all the time, such as SQLite databases, which no file copy captures consistently, and for files too large to copy up front. \
                Their copies in a backup may be inconsistent; the log lists the ones that changed during the backup. Excluding them (excluded_backup_files) is safer for data that can be regenerated. \
                OpenComputers is here by default: Lua programs write its drives at any time, and copying their many small files up front pauses large servers for seconds. \
                Paths are relative to the world folder. Use / as directory separator and * as wildcard; end a folder with "/**" to match everything in it.""")
        @Config.DefaultStringList({ "tempora/**", "**/DistantHorizons.sqlite*", "opencomputers/**" })
        public String[] live_backup_files;

        @Config.Comment("""
                Include BuildCraft's zone maps (buildcraft/zonemap) in backups. They are a picture of the world that BuildCraft redraws as chunks load, \
                so after restoring a backup without them the Zone Planner shows an area blank until its chunks load again. Large worlds have tens of thousands of these files.""")
        @Config.DefaultBoolean(false)
        public boolean backup_buildcraft_zone_maps;

        @Config.Comment("Run backup in a separated thread (recommended)")
        @Config.DefaultBoolean(true)
        public boolean use_separate_thread;

        @Config.Comment("""
                Reduces lag when a backup starts. Only applies when use_separate_thread is enabled.
                Files are copied while the server is running, so backups may contain inconsistent or partially written mod and player data and may not restore correctly. World chunks are not affected by this option.""")
        @Config.DefaultBoolean(false)
        public boolean prefer_speed_over_backup_consistency;

        @Config.Comment("Prints (current size | total size) when backup is done")
        @Config.DefaultBoolean(true)
        public boolean display_file_size;

        @Config.Comment("""
                Skip automatic backups while no players are online and no player activity is pending.
                Login/logout activity permits a final backup after everyone leaves; failed attempts remain pending.
                Retention uses elapsed time, so empty-server periods can leave gaps in policy history.
                Set false for backups while empty, especially if automation keeps changing the world.""")
        @Config.DefaultBoolean(true)
        public boolean need_online_players;

        @Config.Comment("Silence every backup notification except for critical errors.")
        @Config.DefaultBoolean(false)
        public boolean silent_backup;

        @Config.Comment("""
                Size allowance for rotating backup archives in GB. Deletes eligible old backups when exceeded.
                0 = Disabled and backups_to_keep will be used instead, unless retention_policy is set.
                With legacy retention, counts only eligible ZIP files and preserves the newest eligible backup per world.
                Protected custom backups are excluded from the size allowance in both modes.
                Unrecognized/unreadable and future-dated archives are also preserved and excluded.
                With retention_policy, removes the oldest finite-retention backups after age pruning.
                Forever representatives are also excluded from the allowance; total folder size can exceed it.
                The latest backup per world is never removed to meet this allowance, but counts unless otherwise excluded.
                Logs a warning if counted protected backups or failed deletions prevent meeting the allowance.""")
        @Config.DefaultInt(0)
        @Config.RangeInt(min = 0)
        public int max_folder_size;

        @Config.Comment("Delete backups that have a custom name set through /backup start <name>")
        @Config.DefaultBoolean(true)
        public boolean delete_custom_name_backups;

        @Config.Comment("""
                Only include claimed chunks in backup.
                Backups will be much faster and smaller, but any unclaimed chunk will be unrecoverable.""")
        @Config.DefaultBoolean(false)
        public boolean only_backup_claimed_chunks;

        @Config.Comment("""
                Backup entire regions that contain at least one claimed chunk.
                This backs up complete .mca files instead of reconstructing temporary files with only claimed chunks.
                Requires only_backup_claimed_chunks to be enabled.""")
        @Config.DefaultBoolean(false)
        public boolean backup_entire_regions_with_claims;
    }

    public static class Login {

        @Config.Comment("Enables message of the day.")
        @Config.DefaultBoolean(false)
        public boolean enable_motd;

        @Config.Comment("Enables starting items.")
        @Config.DefaultBoolean(false)
        public boolean enable_starting_items;

        @Config.Comment("Message of the day. This will be displayed when player joins the server.")
        @Config.Reloadable("login_motd")
        @Config.DefaultStringList("Hello player!")
        public String[] motd;

        @Config.Comment("Items to give player when they first join the server.\nFormat: '{id:\"ID\",Count:X,Damage:X,tag:{}}', Use /print_item to get NBT of item in your hand.")
        @Config.DefaultStringList({
                "{id:\"minecraft:stone_sword\",Count:1,Damage:1,tag:{display:{Name:\"Epic Stone Sword\"}}}" })
        public String[] starting_items;

        @Config.Ignore
        public List<IChatComponent> motdComponents = null;

        @Config.Ignore
        private List<ItemStack> startingItems = null;

        public List<IChatComponent> getMOTD() {
            if (motdComponents == null) {
                motdComponents = new ArrayList<>();

                if (enable_motd) {
                    for (String s : motd) {
                        motdComponents.add(ForgeHooks.newChatWithLinks(s));
                    }
                }
            }

            return motdComponents;
        }

        public List<ItemStack> getStartingItems() {
            if (startingItems == null) {
                startingItems = new ArrayList<>();

                if (enable_starting_items) {
                    for (String s : starting_items) {
                        try {
                            ItemStack stack = ItemStackSerializer.parseItem(s);

                            if (stack != null) {
                                startingItems.add(stack);
                            }
                        } catch (Exception ex) {
                            ServerUtilities.LOGGER.warn("Failed to parse starting item: {}", s, ex);
                        }
                    }
                }
            }

            return startingItems;
        }
    }

    public static class RanksConfig {

        @Config.Comment("Enables Ranks.")
        @Config.DefaultBoolean(true)
        @Config.LangKey("serverutilities.config.enabled")
        public boolean enabled;

        @Config.Comment("Adds chat colors/rank-specific syntax.")
        @Config.DefaultBoolean(true)
        public boolean override_chat;

        @Config.Comment("Add permissions for commands and allow them to be controlled by ranks.")
        @Config.DefaultBoolean(true)
        public boolean command_permissions;
    }

    public static class WorldConfig {

        public static class WorldLogging {

            @Config.Comment("Enables world logging.")
            @Config.DefaultBoolean(false)
            @Config.LangKey("serverutilities.config.enabled")
            public boolean enabled;

            @Config.Comment("Includes creative players in world logging.")
            @Config.DefaultBoolean(false)
            public boolean include_creative_players;

            @Config.Comment("Includes fake players in world logging.")
            @Config.DefaultBoolean(false)
            public boolean include_fake_players;

            @Config.Comment("Logs block placement.")
            @Config.DefaultBoolean(true)
            public boolean block_placed;

            @Config.Comment("Logs block breaking.")
            @Config.DefaultBoolean(true)
            public boolean block_broken;

            @Config.Comment("Logs item clicking in air.")
            @Config.DefaultBoolean(true)
            public boolean item_clicked_in_air;

            @Config.Comment("Logs player attacks on other players/entites.")
            @Config.DefaultBoolean(true)
            public boolean entity_attacked;

            @Config.Comment("Exclude mobs from entity attack logging.")
            @Config.DefaultBoolean(true)
            public boolean exclude_mob_entity;

            @Config.Comment("Enables chat logging.")
            @Config.DefaultBoolean(false)
            public boolean chat_enable;

            public boolean log(EntityPlayerMP player) {
                return enabled && (include_creative_players || !player.capabilities.isCreativeMode)
                        && (include_fake_players || !ServerUtils.isFake(player));
            }
        }

        public final WorldLogging logging = new WorldLogging();

        public static class RulesFlip {

            @Config.Comment("""
                    Enable flipping specific game rules when server is empty.
                    Note: Flip state is stored on restart. If you disable it probably first stop the server in a unflipped state.""")
            @Config.DefaultBoolean(false)
            public boolean enable_flip_game_rules_when_empty;

            @Config.Comment("Flip specific game rules when server is empty for x seconds.")
            @Config.DefaultInt(60)
            @Config.RangeInt(min = 0, max = 86400)
            public int flip_game_rules_when_empty_seconds;

            @Config.Comment("""
                    Which game rules to flip when server is empty.
                    Example: doDaylightCycle, doWeatherCycle , ...""")
            @Config.DefaultStringList({ "" })
            public String[] flip_game_rules_when_empty_rules;
        }

        @Config.Name("flip_game_rules_when_empty")
        public final RulesFlip flip = new RulesFlip();

        @Config.Comment("Enables chunk claiming.")
        @Config.DefaultBoolean(true)
        @Config.Sync
        public boolean chunk_claiming;

        @Config.Comment("Enables chunk loading. If chunk_claiming is set to false, changing this won't do anything.")
        @Config.DefaultBoolean(true)
        public boolean chunk_loading;

        @Config.Comment("If set to true, explosions and hostile mobs in spawn area will be disabled, players won't be able to attack each other in spawn area.")
        @Config.DefaultBoolean(false)
        public boolean safe_spawn;

        @Config.Comment("Enable spawn area in singleplayer.")
        @Config.DefaultBoolean(false)
        public boolean spawn_area_in_sp;

        @Config.Comment("Dimensions where chunk claiming isn't allowed.")
        @Config.DefaultIntList({})
        public int[] blocked_claiming_dimensions;

        @Config.Comment("""
                Allowed values:
                DEFAULT = Players can choose their own PVP status.
                TRUE = PVP on for everyone.
                FALSE = PVP disabled for everyone.""")
        @Config.DefaultEnum("DEFAULT")
        public EnumTristate enable_pvp;

        @Config.Comment("""
                Allowed values:
                DEFAULT = Teams can decide their explosion setting
                TRUE = Explosions on for everyone.
                FALSE = Explosions disabled for everyone.""")
        @Config.DefaultEnum("DEFAULT")
        public EnumTristate enable_explosions;

        @Config.Comment("""
                Requires chunk_claiming and mixins:endermen to be true.
                Allowed values:
                DEFAULT = Teams can decide their enderman setting
                TRUE = Enderman block interactions on for everyone.
                FALSE = Enderman block interactions disabled for everyone.""")
        @Config.DefaultEnum("DEFAULT")
        public EnumTristate enable_endermen;

        @Config.Comment("Spawn radius. You must set spawn-protection in server.properties file to 0!")
        @Config.DefaultInt(0)
        public int spawn_radius;

        @Config.Comment("Spawn dimension. Overworld by default.")
        @Config.DefaultInt(0)
        public int spawn_dimension;

        @Config.Comment("Unloads erroring chunks if dimension isn't loaded or some other problem occurs.")
        @Config.DefaultBoolean(false)
        public boolean unload_erroring_chunks;

        @Config.Comment("Min /rtp distance")
        @Config.DefaultDouble(1000D)
        public double rtp_min_distance;

        @Config.Comment("Max /rtp distance")
        @Config.DefaultDouble(100000D)
        public double rtp_max_distance;

        @Config.Comment("Max tries /rtp does before failure.")
        @Config.DefaultInt(200)
        public int rtp_max_tries;

        @Config.Comment("Restore the saved yaw and pitch when using /home or /warp. Disabling this preserves the player's current orientation without deleting saved rotations.")
        @Config.DefaultBoolean(true)
        public boolean restore_home_warp_rotation;

        @Config.Comment("""
                List of items that will have right-click function disabled on both sides.
                You can use '/inv disable_right_click' command to do with from in-game.
                Syntax: modid:item:metadata. Set metadata to * to ignore it.""")
        @Config.DefaultStringList({ "" })
        public String[] disabled_right_click_items;

        @Config.Comment("""
                Locked time in ticks in spawn dimension.
                -1 - Disabled
                0 - Morning
                6000 - Noon
                12000 - Evening
                18000 - Midnight""")
        @Config.RangeInt(min = -1, max = 23999)
        @Config.DefaultInt(-1)
        public int forced_spawn_dimension_time;

        @Config.Comment("""
                Locked weather type in spawn dimension.
                -1 - Disabled
                0 - Clear
                1 - Raining
                2 - Thunderstorm""")
        @Config.RangeInt(min = -1, max = 2)
        @Config.DefaultInt(-1)
        public int forced_spawn_dimension_weather;

        @Config.Comment("Disables player damage when they are stuck in walls.")
        @Config.DefaultBoolean(false)
        public boolean disable_player_suffocation_damage;

        @Config.Comment("Show play time in corner.")
        @Config.DefaultBoolean(false)
        public boolean show_playtime;

        @Config.Comment("Enabled Player Sleeping Percentage to skip night. Use the gamerule playersSleepingPercentage to set the percentage. This feature automatically adapts to Witchery (Vampire).")
        @Config.DefaultBoolean(true)
        @Config.ModDetectedDefault(coremod = "ganymedes01.etfuturum.mixinplugin.EtFuturumEarlyMixins", value = "false")
        public boolean enable_player_sleeping_percentage;

        @Config.Comment("Default Player Sleeping. This is only what the gamerule is initially set to, not the active value that is used.")
        @Config.DefaultInt(50)
        @Config.RangeInt(min = 0, max = 100)
        public int player_sleeping_percentage;

        @Config.Comment("The percentage of vampires in coffins required to sleep to night.")
        @Config.DefaultInt(50)
        @Config.RangeInt(min = 0, max = 100)
        public int vampire_sleep_percent;

        @Config.Comment("""
                Allowed values:
                DEFAULT = Teams can decide whether mob spawns are allowed in their claims.
                TRUE = Block mob spawning in all claims.
                FALSE = Allow mob spawning in all claims.""")
        @Config.DefaultEnum("DEFAULT")
        public EnumTristate blockMobSpawningInClaims;

        @Config.Comment("""
                Which enemy types to block when spawning in claims while blockMobSpawningInClaims is set to TRUE
                Allowed values: AMBIENT, WATER_CREATURE, MOB, ANIMAL
                """)
        @Config.DefaultStringList({ "AMBIENT", "WATER_CREATURE", "MOB", "ANIMAL" })
        public String[] mobTypesToBlock;

        @Config.Ignore
        private List<DisabledItem> disabledItems = null;

        private static class DisabledItem {

            private Item item;
            private int metadata;
        }

        public boolean blockDimension(int dimension) {
            if (!ClaimedChunks.isActive()) {
                return true;
            }

            for (int i : blocked_claiming_dimensions) {
                if (i == dimension) {
                    return true;
                }
            }

            return false;
        }

        public boolean isItemRightClickDisabled(ItemStack stack) {
            if (disabledItems == null) {
                disabledItems = new ArrayList<>();

                for (String s : disabled_right_click_items) {
                    String[] s1 = s.split("@", 2);
                    Item item = GameData.getItemRegistry().getObject(s1[0]);

                    if (item != null) {
                        DisabledItem di = new DisabledItem();
                        di.item = item;
                        di.metadata = (s1.length == 1 || s1[1].startsWith("*")) ? OreDictionary.WILDCARD_VALUE
                                : Integer.parseInt(s1[1].trim());
                        disabledItems.add(di);
                    }
                }
            }

            if (disabledItems.isEmpty()) {
                return false;
            }

            Item item = stack.getItem();
            int meta = stack.getItemDamage();

            for (DisabledItem disabledItem : disabledItems) {
                if (disabledItem.item == item
                        && (disabledItem.metadata == OreDictionary.WILDCARD_VALUE || disabledItem.metadata == meta)) {
                    return true;
                }
            }

            return false;
        }
    }

    public static class Tasks {

        public static class Cleanup {

            @Config.Comment("Enables periodic removal of entities")
            @Config.DefaultBoolean(false)
            @Config.LangKey("serverutilities.config.enabled")
            public boolean enabled;

            @Config.Comment("How often the cleanup should run in hours")
            @Config.DefaultDouble(2)
            public double interval;

            @Config.Comment("Include hostile mobs in cleanup")
            @Config.DefaultBoolean(true)
            public boolean hostiles;

            @Config.Comment("Include passive mobs in cleanup")
            @Config.DefaultBoolean(false)
            public boolean passives;

            @Config.Comment("Include items on the ground in cleanup")
            @Config.DefaultBoolean(true)
            public boolean items;

            @Config.Comment("Include experience orbs in cleanup")
            @Config.DefaultBoolean(true)
            public boolean experience;

            @Config.Comment("Silence cleanup warning that are sent prior to starting")
            @Config.DefaultBoolean(false)
            public boolean silent;
        }

        public final Cleanup cleanup = new Cleanup();
    }

    public static class Pregen {

        @Config.Comment("When pregeneration is active, queue this many chunks per tick.")
        @Config.DefaultInt(1)
        public int chunksPerTick;

        @Config.Comment("The maximum time to spend on pregeneration per tick, in milliseconds. Note that chunk unloading also takes time, and isn't limited by this config!")
        @Config.DefaultFloat(25)
        public float timeLimitMs;

        public long timeLimitNanos() {
            return (long) (timeLimitMs * 1_000_000);
        }
    }

    @Config.RequiresMcRestart
    public static class Mixins {

        @Config.Comment("""
                Enable the mixins that control enderman behavior. This is required by world:enable_endermen.
                Allowed values:
                TRUE = Enable the enderman mixins.
                FALSE = Disable the enderman mixins.""")
        @Config.DefaultBoolean(true)
        public boolean endermen;

        @Config.Comment("Adds a permission node (serverutilities.bypass_player_limit) that allows for joining while server is full.")
        @Config.DefaultBoolean(true)
        public boolean bypassPlayerLimit;

        @Config.Comment("Enable grief protection for farmland trampling.")
        @Config.DefaultBoolean(true)
        public boolean farmlandTramplingProtection;

        @Config.Comment("Replaces the vanilla player list (TAB overlay) with a modern-style tab list featuring player heads, dynamic columns, and header/footer support.")
        @Config.DefaultBoolean(true)
        public boolean modernTabOverlay;
    }

    public static class MOTD {

        @Config.Comment("Whether the custom configurable server MotD, with color codes and variable support, is enabled")
        @Config.DefaultBoolean(false)
        @Config.LangKey("serverutilities.motd.enabled")
        public boolean enabled;

        @Config.Comment("The rate at which the custom, configurable, server MotD updates (in milliseconds between updates)")
        @Config.RangeInt(min = 50)
        @Config.DefaultInt(5000)
        @Config.Reloadable("server_motd")
        @Config.LangKey("serverutilities.motd.update_frequency")
        public int updateFrequency;

        @Config.Comment("First line of MOTD. Supports color codes (§) and variables; see https://github.com/GTNewHorizons/ServerUtilities/wiki/Variables for the full list.")
        @Config.DefaultString("§6§lMy Minecraft Server")
        @Config.Reloadable("server_motd")
        @Config.LangKey("serverutilities.motd.line1")
        public String line1;

        @Config.Comment("Second line of MOTD. Supports color codes (§) and variables; see https://github.com/GTNewHorizons/ServerUtilities/wiki/Variables for the full list.")
        @Config.DefaultString("§aUptime: §f{uptime} §7| §bTPS: §f{tps}")
        @Config.Reloadable("server_motd")
        @Config.LangKey("serverutilities.motd.line2")
        public String line2;
    }

    public static class Transfer {

        @Config.Comment("Enable the /transfer command and transfer packet.")
        @Config.DefaultBoolean(true)
        public boolean enabled;

        @Config.Comment("Whitelist of allowed transfer hostnames. Empty = allow all.")
        @Config.DefaultStringList({})
        public String[] whitelist;
    }

    public static class Tab {

        @Config.Comment("Show player head icons in the modern tab overlay.")
        @Config.DefaultBoolean(true)
        @Config.Sync
        public boolean showPlayerHeads;

        @Config.Comment("Show numeric ping value (e.g. 42ms) next to the signal bars.")
        @Config.DefaultBoolean(true)
        @Config.Sync
        public boolean showPingNumber;

        @Config.Comment("Show signal bars in the modern tab overlay.")
        @Config.DefaultBoolean(true)
        @Config.Sync
        public boolean showPingBars;

        @Config.Comment("Header text for the modern tab overlay. Use & for color/format codes, \\n for line breaks. Supports variables, updated once a second; see https://github.com/GTNewHorizons/ServerUtilities/wiki/Variables for the full list. Overridden by proxy plugin channel.")
        @Config.DefaultString("&b&lGTNH Server\\n&7A modern tab list for 1.7.10")
        @Config.Sync
        public String headerText;

        @Config.Comment("Footer text for the modern tab overlay. Use & for color/format codes, \\n for line breaks. Supports the same variables as the header. Overridden by proxy plugin channel.")
        @Config.DefaultString("&7Ping: &a< 150ms &e< 300ms &c< 600ms &4< 1000ms &8>= 1000ms\\n&8Powered by &dServerUtilities")
        @Config.Sync
        public String footerText;
    }
}
