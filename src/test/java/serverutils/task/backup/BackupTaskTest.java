package serverutils.task.backup;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntSupplier;

import net.minecraft.entity.player.EntityPlayerMP;

import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;

import serverutils.ServerUtilitiesConfig;

public class BackupTaskTest extends BackupFixtures.Tests {

    private MockedStatic<BackupCoordinator> coordinator;
    private BackupTask task;
    private IntSupplier previousInterval;
    private final List<BackupRoutine> started = new ArrayList<>();

    @Before
    public void beforeEach() throws ReflectiveOperationException {
        testSetup();

        BackupFixtures.setStatic(BackupTask.class, "lastPlayerActivity", Instant.MIN);
        BackupFixtures.setStatic(BackupTask.class, "pausedUntil", null);
        BackupFixtures.setStatic(BackupRoutine.class, "lastSuccessfulBackup", Instant.MIN);

        task = new BackupTask(universe);
        BackupTask.cancelWaiting();
        previousInterval = BackupTask.autosaveInterval;
        BackupTask.autosaveInterval = () -> 900;

        coordinator = mockStatic(BackupCoordinator.class);
        coordinator.when(() -> BackupCoordinator.startBackup(any())).thenAnswer(call -> {
            started.add(call.getArgument(0));
            return true;
        });
    }

    @After
    public void afterEach() {
        BackupTask.clock = Clock.systemUTC();
        BackupTask.autosaveInterval = previousInterval;
        BackupTask.cancelWaiting();
        coordinator.close();
        testReset();
    }

    /** Runs the task, then the autosave it waits for. */
    private void runScheduled() {
        task.execute(universe);
        BackupTask.onAutosave(server);
    }

    private static void setTime(Instant now) {
        BackupTask.clock = Clock.fixed(now, ZoneOffset.UTC);
    }

    @Test
    public void execute_whenNothingRunning_ShouldStartBackup() {
        runScheduled();
        coordinator.verify(() -> BackupCoordinator.startBackup(any()), times(1));
    }

    @Test
    public void execute_whenBackupIsRunning_ShouldDiscard() {
        coordinator.when(() -> BackupCoordinator.startBackup(any())).thenReturn(false);
        runScheduled();
        coordinator.verify(() -> BackupCoordinator.startBackup(any()), times(1));
    }

    @Test
    public void execute_whenBackupsDisabled_ShouldSkip() {
        ServerUtilitiesConfig.backups.enable_backups = false;

        runScheduled();
        coordinator.verify(() -> BackupCoordinator.startBackup(any()), never());
    }

    @Test
    public void execute_whenRequiresPlayer_andNoPlayerActivity_ShouldSkip() {
        ServerUtilitiesConfig.backups.need_online_players = true;

        runScheduled();
        coordinator.verify(() -> BackupCoordinator.startBackup(any()), never());
    }

    @Test
    public void execute_whenRequiresPlayer_andNoActivitySinceLastBackup_ShouldSkip()
            throws ReflectiveOperationException {
        ServerUtilitiesConfig.backups.need_online_players = true;
        BackupTask.newPlayerActivity();
        BackupFixtures.setStatic(BackupRoutine.class, "lastSuccessfulBackup", Instant.now().plusSeconds(60));

        runScheduled();
        coordinator.verify(() -> BackupCoordinator.startBackup(any()), never());
    }

    @Test
    public void onAutosave_whenRequiresPlayer_andAManualBackupCoveredTheActivity_ShouldSkip()
            throws ReflectiveOperationException {
        ServerUtilitiesConfig.backups.need_online_players = true;
        BackupTask.newPlayerActivity();
        task.execute(universe);
        // A manual backup ran while the scheduled one waited for the autosave
        BackupFixtures.setStatic(BackupRoutine.class, "lastSuccessfulBackup", Instant.now().plusSeconds(60));

        BackupTask.onAutosave(server);
        coordinator.verify(() -> BackupCoordinator.startBackup(any()), never());
    }

    @Test
    public void execute_whenRequiresPlayer_andRecentActivity_ShouldStartBackup() {
        ServerUtilitiesConfig.backups.need_online_players = true;
        BackupTask.newPlayerActivity();

        runScheduled();
        coordinator.verify(() -> BackupCoordinator.startBackup(any()), times(1));
    }

    @Test
    public void execute_whenRequiresPlayer_andPlayersOnline_ShouldStartBackup() {
        ServerUtilitiesConfig.backups.need_online_players = true;
        addPlayer();

        runScheduled();
        coordinator.verify(() -> BackupCoordinator.startBackup(any()), times(1));
    }

    @Test
    public void timedPause_ShouldSkipUntilExpiry_ThenRunOnSchedule() {
        Instant start = Instant.parse("2026-11-23T12:00:00Z");
        setTime(start);
        BackupTask.pauseBackupsFor(6 * 3_600_000L);

        setTime(start.plusSeconds(6 * 3600).minusMillis(1));
        runScheduled();
        coordinator.verify(() -> BackupCoordinator.startBackup(any()), never());

        setTime(start.plusSeconds(6 * 3600));
        runScheduled();
        coordinator.verify(() -> BackupCoordinator.startBackup(any()), times(1));
        Assert.assertFalse(BackupTask.isPaused());
    }

    @Test
    public void timedPause_ShouldReplaceIndefinitePause_AndViceVersa() {
        Instant start = Instant.parse("2026-11-23T12:00:00Z");
        setTime(start);

        BackupTask.pauseBackups();
        BackupTask.pauseBackupsFor(60_000L);
        setTime(start.plusSeconds(60));
        Assert.assertFalse("timed pause replaced the indefinite one", BackupTask.isPaused());

        BackupTask.pauseBackupsFor(60_000L);
        Assert.assertTrue("indefinite pause replaces a timed one", BackupTask.pauseBackups());
        setTime(start.plusSeconds(3600));
        Assert.assertTrue(BackupTask.isPaused());
    }

    @Test
    public void resume_afterExpiry_ReportsNotPaused() {
        Instant start = Instant.parse("2026-11-23T12:00:00Z");
        setTime(start);
        BackupTask.pauseBackupsFor(1_000L);

        setTime(start.plusSeconds(1));
        Assert.assertFalse(BackupTask.resumeBackups());
    }

    @Test(expected = ArithmeticException.class)
    public void pauseFor_whenEndTimeOverflows_ShouldThrow() {
        BackupTask.pauseBackupsFor(Long.MAX_VALUE);
    }

    @Test
    public void lastPlayerLogout_ShouldEndTimedPause() {
        EntityPlayerMP leaving = addPlayer();
        BackupTask.pauseBackupsFor(3_600_000L);

        BackupTask.onPlayerLoggedOut(server, leaving);
        Assert.assertFalse(BackupTask.isPaused());
    }

    @Test
    public void logout_whenOthersOnline_ShouldStayPaused() {
        EntityPlayerMP leaving = addPlayer();
        addPlayer();
        BackupTask.pauseBackups();

        BackupTask.onPlayerLoggedOut(server, leaving);
        Assert.assertTrue(BackupTask.isPaused());
    }

    @Test
    public void execute_WaitsForTheAutosave_ThenStartsWithoutSavingAgain() {
        task.execute(universe);
        coordinator.verify(() -> BackupCoordinator.startBackup(any()), never());

        BackupTask.onAutosave(server);
        coordinator.verify(() -> BackupCoordinator.startBackup(any()), times(1));
        Assert.assertTrue(started.get(0).isAfterAutosave());

        BackupTask.onAutosave(server);
        coordinator.verify(() -> BackupCoordinator.startBackup(any()), times(1));
    }

    @Test
    public void tick_WhenTheAutosaveIsLate_StartsWithoutIt() {
        when(server.getTickCounter()).thenReturn(100);
        task.execute(universe);

        when(server.getTickCounter()).thenReturn(1000);
        BackupTask.tick(server);
        coordinator.verify(() -> BackupCoordinator.startBackup(any()), never());

        when(server.getTickCounter()).thenReturn(1001);
        BackupTask.tick(server);
        BackupTask.onAutosave(server);
        coordinator.verify(() -> BackupCoordinator.startBackup(any()), times(1));
        Assert.assertFalse(started.get(0).isAfterAutosave());
    }

    @Test
    public void tick_WhenTheTimerFiresAgainWhileWaiting_KeepsTheFirstDeadline() {
        when(server.getTickCounter()).thenReturn(100);
        task.execute(universe);
        when(server.getTickCounter()).thenReturn(600);
        task.execute(universe);

        when(server.getTickCounter()).thenReturn(1001);
        BackupTask.tick(server);
        coordinator.verify(() -> BackupCoordinator.startBackup(any()), times(1));
    }

    @Test
    public void execute_WhenTheAutosaveIntervalIsLong_StartsNow() {
        BackupTask.autosaveInterval = () -> 72_000;

        task.execute(universe);

        coordinator.verify(() -> BackupCoordinator.startBackup(any()), times(1));
        Assert.assertFalse(started.get(0).isAfterAutosave());
    }

    @Test
    public void onAutosave_WhenPausedMeanwhile_Skips() {
        task.execute(universe);
        BackupTask.pauseBackups();

        BackupTask.onAutosave(server);

        coordinator.verify(() -> BackupCoordinator.startBackup(any()), never());
    }

    @Test
    public void cancelWaiting_DropsTheWaitingBackup() {
        task.execute(universe);
        BackupTask.cancelWaiting();

        BackupTask.onAutosave(server);

        coordinator.verify(() -> BackupCoordinator.startBackup(any()), never());
    }
}
