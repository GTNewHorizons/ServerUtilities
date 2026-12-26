package serverutils.task.backup;

import static serverutils.ServerUtilitiesConfig.backups;

import java.time.Clock;
import java.time.Instant;
import java.util.function.IntSupplier;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;

import serverutils.ServerUtilities;
import serverutils.lib.OtherMods;
import serverutils.lib.data.Universe;
import serverutils.lib.math.Ticks;
import serverutils.task.Task;

public class BackupTask extends Task {

    private static final long SP_PAUSE_GAP_MILLIS = 1000L;
    private static Instant lastPlayerActivity = Instant.MIN;
    private static volatile Instant pausedUntil = null;
    static Clock clock = Clock.systemUTC();

    private static final int VANILLA_AUTOSAVE_INTERVAL = 900;
    /** The longest autosave interval, in ticks, that a scheduled backup waits for. */
    private static final int MAX_AUTOSAVE_WAIT = 5 * 60 * 20;
    static IntSupplier autosaveInterval = BackupTask::readAutosaveInterval;

    /** A scheduled backup waiting for the next autosave, so it can use that save instead of saving again. */
    private static BackupRoutine waiting;
    private static int waitingSince;
    private static int waitTicks;

    private final boolean integratedServer;
    private long lastCheckMillis;

    public BackupTask(Universe universe) {
        super(
                clock.millis(),
                Ticks.getFromMillis(BackupDuration.parse(BackupDuration.normalizeTimer(backups.backup_timer))),
                true);
        if (getNextTime() < 0) throw new IllegalArgumentException("backup_timer exceeds scheduling range");
        integratedServer = !universe.server.isDedicatedServer();
        lastCheckMillis = clock.millis();
    }

    @Override
    public boolean isComplete(Universe universe) {
        final long now = clock.millis();
        if (integratedServer) {
            final long gap = now - lastCheckMillis;
            if (gap > SP_PAUSE_GAP_MILLIS) nextTime += gap;
        }
        lastCheckMillis = now;
        return now >= nextTime;
    }

    @Override
    public void execute(Universe universe) {
        MinecraftServer server = universe.server;
        if (!isDue(server)) return;

        // The backup already waiting covers this run. Replacing it would push back its fallback start every time.
        if (waiting != null) return;

        BackupRoutine routine = new BackupRoutine(universe, BackupRoutine.Options.fromConfig());
        int interval = autosaveInterval.getAsInt();
        if (interval > 0 && interval <= MAX_AUTOSAVE_WAIT) {
            waiting = routine;
            waitingSince = server.getTickCounter();
            waitTicks = interval;
        } else {
            start(routine);
        }
    }

    /**
     * Whether a scheduled backup should run now. Checked again when a waiting backup starts, since a manual backup
     * meanwhile may already have covered the players' activity.
     */
    private static boolean isDue(MinecraftServer server) {
        if (!backups.enable_backups) return false;

        if (isPaused()) {
            ServerUtilities.LOGGER.debug("Backup skipped, because it's currently paused.");
            return false;
        }

        if (hasOnlinePlayers(server)) lastPlayerActivity = Instant.now();
        return !backups.need_online_players || lastPlayerActivity.isAfter(BackupRoutine.getLastSuccessTime());
    }

    /** Called on the server thread right after the autosave has saved the players and worlds. */
    public static void onAutosave(MinecraftServer server) {
        BackupRoutine routine = waiting;
        if (routine == null) return;
        waiting = null;
        if (!isDue(server)) return;
        routine.startAfterAutosave();
        start(routine);
    }

    /** Starts the waiting backup without the autosave if it hasn't come in time, as when a mod disables it. */
    public static void tick(MinecraftServer server) {
        BackupRoutine routine = waiting;
        if (routine == null || server.getTickCounter() - waitingSince <= waitTicks) return;
        waiting = null;
        if (!isDue(server)) return;
        ServerUtilities.LOGGER.info("No autosave within {} ticks, starting the scheduled backup without it", waitTicks);
        start(routine);
    }

    public static void cancelWaiting() {
        waiting = null;
    }

    private static void start(BackupRoutine routine) {
        if (!backups.enable_backups || isPaused()) return;
        if (!BackupCoordinator.startBackup(routine)) {
            if (BackupCoordinator.hasAbandonedBackup()) {
                // Can last until restart if the worker is stuck, so this must not go unnoticed
                ServerUtilities.LOGGER.warn(
                        "Did not execute scheduled backup: a backup stopped earlier is still running and blocks new ones until it finishes. Check the backup storage if this persists.");
            } else {
                ServerUtilities.LOGGER.info("Did not execute scheduled backup, another backup was in progress.");
            }
        }
    }

    private static int readAutosaveInterval() {
        if (!OtherMods.isHodgepodgeLoaded()) return VANILLA_AUTOSAVE_INTERVAL;
        try {
            return Class.forName("com.mitchej123.hodgepodge.config.TweaksConfig").getField("autoSaveInterval")
                    .getInt(null);
        } catch (ReflectiveOperationException e) {
            return VANILLA_AUTOSAVE_INTERVAL;
        }
    }

    public static void newPlayerActivity() {
        lastPlayerActivity = Instant.now();
    }

    private static boolean hasOnlinePlayers(MinecraftServer server) {
        return !server.getConfigurationManager().playerEntityList.isEmpty();
    }

    public static boolean pauseBackups() {
        if (Instant.MAX.equals(pausedUntil)) {
            return false;
        }
        pausedUntil = Instant.MAX;
        return true;
    }

    public static Instant pauseBackupsFor(long millis) {
        pausedUntil = Instant.ofEpochMilli(Math.addExact(clock.millis(), millis));
        return pausedUntil;
    }

    public static boolean resumeBackups() {
        if (!isPaused()) {
            return false;
        }
        pausedUntil = null;
        return true;
    }

    public static boolean isPaused() {
        if (pausedUntil != null && !clock.instant().isBefore(pausedUntil)) {
            pausedUntil = null;
            ServerUtilities.LOGGER.info("Automatic backups resumed, the pause expired.");
        }
        return pausedUntil != null;
    }

    public static void onPlayerLoggedOut(MinecraftServer server, EntityPlayerMP leavingPlayer) {
        if (isPaused() && isLastPlayer(server, leavingPlayer)) {
            resumeBackups();
            ServerUtilities.LOGGER.info("The last player logged out, resuming automatic backups");
        }
    }

    private static boolean isLastPlayer(MinecraftServer server, EntityPlayerMP leavingPlayer) {
        for (Object player : server.getConfigurationManager().playerEntityList) {
            if (player != leavingPlayer) {
                return false;
            }
        }
        return true;
    }
}
