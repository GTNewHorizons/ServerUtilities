package serverutils.task.backup;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.world.MinecraftException;
import net.minecraft.world.World;
import net.minecraft.world.WorldProvider;
import net.minecraft.world.WorldServer;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

public class BackupRoutineWorldSavingTest {

    private static final Predicate<WorldServer> IDLE = w -> true;

    private WorldServer world;
    private final Object owner = new Object();

    @BeforeClass
    public static void beforeAll() {
        BackupFixtures.setupDefaultOptions();
    }

    @Before
    public void beforeEach() throws ReflectiveOperationException {
        world = mockWorld(false);
    }

    @After
    public void afterEach() {
        BackupRoutine.resumeWorldSaving();
        BackupRoutine.clearDeferredUnloads();
    }

    private void suspend(Object owner) throws MinecraftException {
        BackupRoutine.suspendWorldSaving(owner, new WorldServer[] { world, null });
    }

    /** Dimensions that load mid-backup are logged by id, so they need a provider. */
    private static WorldServer mockWorld(boolean levelSaving) throws ReflectiveOperationException {
        WorldServer mock = mock(WorldServer.class);
        Field provider = World.class.getDeclaredField("provider");
        provider.setAccessible(true);
        provider.set(mock, mock(WorldProvider.class));
        mock.levelSaving = levelSaving;
        return mock;
    }

    private static void assertBlocked(Future<?>... futures) throws InterruptedException {
        Thread.sleep(200);
        for (Future<?> future : futures) {
            assertFalse("Must wait for the in-flight suspension to finish", future.isDone());
        }
    }

    @Test(timeout = 30_000)
    public void suspendWorldSaving_HoldsLockAcrossFlush() throws Exception {
        world.levelSaving = false;
        CountDownLatch inFlush = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            inFlush.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("never released");
            return null;
        }).when(world).saveAllChunks(true, null);

        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            Future<?> suspending = pool.submit(() -> {
                suspend(owner);
                return null;
            });
            assertTrue(inFlush.await(5, TimeUnit.SECONDS));

            // Anything that got in here would see (or undo) a half-finished suspension.
            Future<?> resuming = pool.submit(() -> { BackupRoutine.resumeWorldSaving(); });
            Future<?> querying = pool.submit(BackupRoutine::isWorldSavingSuspended);
            Future<?> loading = pool.submit(() -> { BackupRoutine.suspendLoadedWorld(world); });
            assertBlocked(resuming, querying, loading);

            release.countDown();
            suspending.get(5, TimeUnit.SECONDS);
            resuming.get(5, TimeUnit.SECONDS);
            querying.get(5, TimeUnit.SECONDS);
            loading.get(5, TimeUnit.SECONDS);

            // Without the lock the resume lands mid-flush and the suspension then re-disables saving for good.
            assertFalse(BackupRoutine.isWorldSavingSuspended());
            assertFalse("Original state must be restored", world.levelSaving);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test(timeout = 60_000)
    public void worldSaving_UnderConcurrentUse_NeverCorruptsState() throws Exception {
        int threads = 8;
        int operations = 5_000;
        WorldServer[] worlds = new WorldServer[4];
        List<WorldServer> all = new ArrayList<>();
        for (int i = 0; i < worlds.length; i++) {
            worlds[i] = mockWorld(i % 2 == 0);
            all.add(worlds[i]);
        }
        // Dimensions that load while a backup is running.
        WorldServer[] late = { mockWorld(true), mockWorld(false) };
        all.addAll(Arrays.asList(late));
        List<Boolean> original = new ArrayList<>();
        for (WorldServer each : all) original.add(each.levelSaving);

        Queue<Throwable> failures = new ConcurrentLinkedQueue<>();
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int t = 0; t < threads; t++) {
                Object threadOwner = new Object();
                pool.execute(() -> {
                    try {
                        start.await();
                        ThreadLocalRandom random = ThreadLocalRandom.current();
                        for (int i = 0; i < operations; i++) {
                            switch (random.nextInt(5)) {
                                case 0:
                                    try {
                                        BackupRoutine.suspendWorldSaving(threadOwner, worlds);
                                    } catch (IllegalStateException alreadySuspended) {
                                        // Expected whenever another thread holds the suspension.
                                    }
                                    break;
                                case 1:
                                    BackupRoutine.resumeWorldSaving(threadOwner);
                                    break;
                                case 2:
                                    BackupRoutine.resumeWorldSaving();
                                    break;
                                case 3:
                                    BackupRoutine.suspendLoadedWorld(late[random.nextInt(late.length)]);
                                    break;
                                default:
                                    BackupRoutine.isWorldSavingSuspended();
                            }
                        }
                    } catch (Throwable e) {
                        failures.add(e);
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertTrue("Deadlocked or stalled", done.await(30, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }

        if (!failures.isEmpty()) throw new AssertionError("Concurrent use failed", failures.peek());

        BackupRoutine.resumeWorldSaving();
        assertFalse(BackupRoutine.isWorldSavingSuspended());
        for (int i = 0; i < all.size(); i++) {
            assertEquals("World " + i + " must end in its original state", original.get(i), all.get(i).levelSaving);
        }
    }

    @Test
    public void suspendWorldSaving_WhenSavingAlreadyOff_StillSavesAndKeepsItOff() throws MinecraftException {
        world.levelSaving = true;
        doAnswer(invocation -> {
            assertFalse("Backup must force a current chunk save", world.levelSaving);
            return null;
        }).when(world).saveAllChunks(true, null);

        suspend(owner);
        verify(world).saveAllChunks(true, null);
        assertTrue(world.levelSaving);
        assertTrue(BackupRoutine.isWorldSavingSuspended());

        BackupRoutine.resumeWorldSaving(owner);
        assertTrue("Saving was off before the backup, so it stays off", world.levelSaving);
        assertFalse(BackupRoutine.isWorldSavingSuspended());
    }

    @Test
    public void suspendWorldSaving_WhenSavingOn_RestoresItAfterwards() throws MinecraftException {
        world.levelSaving = false;

        suspend(owner);
        assertTrue(world.levelSaving);

        BackupRoutine.resumeWorldSaving(owner);
        assertFalse(world.levelSaving);
    }

    @Test
    public void savingFrozen_OnlyAfterTheBackupsOwnSaveUntilResume() throws MinecraftException {
        doAnswer(invocation -> {
            // The suspending save writes world data itself, so it must not be held back
            assertFalse(BackupRoutine.isSavingFrozen());
            assertFalse(BackupRoutine.holdDirectSave());
            return null;
        }).when(world).saveAllChunks(true, null);
        assertFalse(BackupRoutine.isSavingFrozen());

        suspend(owner);
        verify(world).saveAllChunks(true, null);
        assertTrue(BackupRoutine.isSavingFrozen());
        assertTrue(BackupRoutine.holdDirectSave());

        BackupRoutine.resumeWorldSaving(new Object());
        assertTrue("Only the owner resumes", BackupRoutine.isSavingFrozen());
        BackupRoutine.resumeWorldSaving(owner);
        assertFalse(BackupRoutine.isSavingFrozen());
        assertFalse(BackupRoutine.holdDirectSave());
    }

    @Test
    public void savingFrozen_WhenSaveFails_StaysOff() throws MinecraftException {
        doThrow(new MinecraftException("save failed")).when(world).saveAllChunks(true, null);

        assertThrows(MinecraftException.class, () -> suspend(owner));
        assertFalse(BackupRoutine.isSavingFrozen());
    }

    @Test
    public void suspendWorldSaving_WhenSaveFails_RestoresBeforeThrowing() throws MinecraftException {
        world.levelSaving = false;
        MinecraftException failure = new MinecraftException("save failed");
        doThrow(failure).when(world).saveAllChunks(true, null);

        assertSame(failure, assertThrows(MinecraftException.class, () -> suspend(owner)));
        assertFalse(world.levelSaving);
        assertFalse(BackupRoutine.isWorldSavingSuspended());
    }

    @Test
    public void suspendWorldSaving_WhenAlreadySuspended_RejectsAndLeavesFirstAlone() throws MinecraftException {
        world.levelSaving = false;
        Object other = new Object();

        suspend(owner);
        assertThrows(IllegalStateException.class, () -> suspend(other));

        assertTrue("The rejected attempt must not resume saving", world.levelSaving);
        assertTrue(BackupRoutine.isWorldSavingSuspended());

        // The rejected routine's cleanup still runs, and must not undo the first backup's suspension.
        BackupRoutine.resumeWorldSaving(other);
        assertTrue(world.levelSaving);
        assertTrue(BackupRoutine.isWorldSavingSuspended());

        BackupRoutine.resumeWorldSaving(owner);
        assertFalse("The original state is restored by the owner", world.levelSaving);
        assertFalse(BackupRoutine.isWorldSavingSuspended());
    }

    @Test
    public void suspendWorldSaving_AfterResume_Succeeds() throws MinecraftException {
        suspend(owner);
        BackupRoutine.resumeWorldSaving(owner);

        suspend(new Object());

        assertTrue(BackupRoutine.isWorldSavingSuspended());
    }

    @Test
    public void resumeWorldSaving_WhenNothingSuspended_DoesNothing() {
        world.levelSaving = true;

        BackupRoutine.resumeWorldSaving(owner);
        BackupRoutine.resumeWorldSaving();

        assertTrue(world.levelSaving);
    }

    @Test
    public void resumeWorldSaving_WithoutOwner_ResumesWhoeverSuspended() throws MinecraftException {
        world.levelSaving = false;

        suspend(owner);
        BackupRoutine.resumeWorldSaving();

        assertFalse(world.levelSaving);
        assertFalse(BackupRoutine.isWorldSavingSuspended());
    }

    private static WorldServer worldWithPlayers(int players) throws ReflectiveOperationException {
        WorldServer mock = mockWorld(false);
        mock.playerEntities = new ArrayList<>();
        for (int i = 0; i < players; i++) mock.playerEntities.add(mock(EntityPlayer.class));
        return mock;
    }

    @Test
    public void deferUnloads_WhileSuspended_HoldsUnloadsUntilResume() throws Exception {
        Map<Integer, WorldServer> worlds = new HashMap<>();
        worlds.put(1, worldWithPlayers(0));
        worlds.put(7, worldWithPlayers(0));
        List<Integer> queue = new ArrayList<>(Arrays.asList(1, 7));

        suspend(owner);
        BackupRoutine.deferUnloads(queue, worlds::get, IDLE);
        assertTrue(queue.isEmpty());
        queue.add(1);
        BackupRoutine.deferUnloads(queue, worlds::get, IDLE);
        assertTrue(queue.isEmpty());

        BackupRoutine.resumeWorldSaving(owner);
        BackupRoutine.deferUnloads(queue, worlds::get, IDLE);
        assertEquals(Arrays.asList(1, 7), queue);

        queue.clear();
        BackupRoutine.deferUnloads(queue, worlds::get, IDLE);
        assertTrue("Each held unload is queued once", queue.isEmpty());
    }

    @Test
    public void deferUnloads_AfterResume_SkipsWorldsUnloadedOrWithPlayers() throws Exception {
        Map<Integer, WorldServer> worlds = new HashMap<>();
        worlds.put(1, worldWithPlayers(1));
        worlds.put(3, worldWithPlayers(0));
        worlds.put(4, worldWithPlayers(0));
        List<Integer> queue = new ArrayList<>(Arrays.asList(1, 2, 3, 4));

        suspend(owner);
        BackupRoutine.deferUnloads(queue, worlds::get, IDLE);
        BackupRoutine.resumeWorldSaving(owner);
        queue.add(4);
        BackupRoutine.deferUnloads(queue, worlds::get, IDLE);

        assertEquals(Arrays.asList(4, 3), queue);
    }

    @Test
    public void deferUnloads_AfterResume_KeepsIdleDimensionsThatLoadedChunksSince() throws Exception {
        Map<Integer, WorldServer> worlds = new HashMap<>();
        for (int id = 2; id <= 4; id++) worlds.put(id, worldWithPlayers(0));
        Set<WorldServer> busy = new HashSet<>();
        busy.add(worlds.get(3));
        Predicate<WorldServer> idle = w -> !busy.contains(w);
        List<Integer> queue = new ArrayList<>(Arrays.asList(2, 3, 4));

        suspend(owner);
        BackupRoutine.deferUnloads(queue, worlds::get, idle);
        busy.add(worlds.get(2));
        busy.add(worlds.get(4));
        // A mod asks for 4 to unload, chunks and all
        queue.add(4);
        BackupRoutine.deferUnloads(queue, worlds::get, idle);
        BackupRoutine.resumeWorldSaving(owner);
        BackupRoutine.deferUnloads(queue, worlds::get, idle);

        assertEquals("Only unloads a mod asked for go ahead with chunks loaded", Arrays.asList(3, 4), queue);
    }

    @Test
    public void deferUnloads_WhenNotSuspended_LeavesTheQueue() throws Exception {
        List<Integer> queue = new ArrayList<>(Arrays.asList(5));

        BackupRoutine.deferUnloads(queue, id -> { throw new AssertionError("Nothing held to look up"); }, IDLE);

        assertEquals(Arrays.asList(5), queue);
    }

    @Test
    public void clearDeferredUnloads_ForgetsHeldUnloads() throws Exception {
        WorldServer empty = worldWithPlayers(0);
        List<Integer> queue = new ArrayList<>(Arrays.asList(5));
        suspend(owner);
        BackupRoutine.deferUnloads(queue, id -> empty, IDLE);
        BackupRoutine.resumeWorldSaving(owner);

        BackupRoutine.clearDeferredUnloads();
        BackupRoutine.deferUnloads(queue, id -> empty, IDLE);

        assertTrue(queue.isEmpty());
    }

    @Test
    public void suspendWorldSaving_AfterAutosave_SavesOnlyWorldsWithSavingOff() throws Exception {
        WorldServer savedOff = mockWorld(true);

        int saved = BackupRoutine.suspendWorldSaving(owner, new WorldServer[] { world, savedOff, null }, true);

        assertEquals(1, saved);
        verify(world, never()).saveAllChunks(anyBoolean(), any());
        verify(world).checkSessionLock();
        verify(savedOff).saveAllChunks(true, null);
        assertTrue(world.levelSaving);
        assertTrue(savedOff.levelSaving);

        BackupRoutine.resumeWorldSaving(owner);
        assertFalse(world.levelSaving);
        assertTrue(savedOff.levelSaving);
    }

    @Test
    public void suspendWorldSaving_AfterAutosave_WhenTheSessionLockIsLost_Throws() throws Exception {
        doThrow(new MinecraftException("lost")).when(world).checkSessionLock();

        assertThrows(
                MinecraftException.class,
                () -> BackupRoutine.suspendWorldSaving(owner, new WorldServer[] { world }, true));

        assertFalse(BackupRoutine.isWorldSavingSuspended());
        assertFalse(world.levelSaving);
    }
}
