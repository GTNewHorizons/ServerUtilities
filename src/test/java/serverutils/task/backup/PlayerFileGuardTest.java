package serverutils.task.backup;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class PlayerFileGuardTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private final UUID id = UUID.randomUUID();
    private File world;
    private File spool;
    private PlayerFileGuard guard;
    private final List<WorldFile> files = new ArrayList<>();

    @BeforeClass
    public static void beforeAll() {
        BackupFixtures.setupDefaultOptions();
    }

    @Before
    public void setUp() throws IOException {
        world = temp.newFolder("world");
        spool = temp.newFile("spool.bin");
        Files.write(spool.toPath(), new byte[] { 7, 7, 7 });
    }

    @After
    public void tearDown() throws IOException {
        if (guard != null) guard.close();
    }

    @Test
    public void isPlayerFile_PlayerdataStatsAndModPlayerFilesInTheWorld() {
        assertTrue(PlayerFileGuard.isPlayerFile(file(BackupCandidates.OVERWORLD, "playerdata/" + id + ".dat")));
        assertTrue(PlayerFileGuard.isPlayerFile(file(BackupCandidates.OVERWORLD, "playerdata/Steve.baub")));
        assertTrue(PlayerFileGuard.isPlayerFile(file(BackupCandidates.OVERWORLD, "stats/" + id + ".json")));
        assertFalse(PlayerFileGuard.isPlayerFile(file(BackupCandidates.OVERWORLD, "playerdata/nested/a.dat")));
        assertFalse(PlayerFileGuard.isPlayerFile(file(BackupCandidates.OVERWORLD, "playerdata.dat")));
        assertFalse(PlayerFileGuard.isPlayerFile(file(BackupCandidates.OVERWORLD, "data/playerdata")));
        assertFalse(PlayerFileGuard.isPlayerFile(file("DIM7", "playerdata/" + id + ".dat")));
        assertFalse(PlayerFileGuard.isPlayerFile(file(null, "playerdata/" + id + ".dat")));

        assertTrue(PlayerFileGuard.isPlayerFile(file(BackupCandidates.OVERWORLD, "NEI/players/Steve.dat")));
        assertTrue(PlayerFileGuard.isPlayerFile(file(BackupCandidates.OVERWORLD, "logisticspipes/" + id + ".info")));
        assertTrue(PlayerFileGuard.isPlayerFile(file(BackupCandidates.OVERWORLD, "logisticspipes/names/Steve.info")));
        assertFalse(PlayerFileGuard.isPlayerFile(file(BackupCandidates.OVERWORLD, "NEI/world.dat")));
        assertFalse(PlayerFileGuard.isPlayerFile(file(BackupCandidates.OVERWORLD, "NEI/players/Steve.cfg")));
        assertFalse(PlayerFileGuard.isPlayerFile(file(BackupCandidates.OVERWORLD, "NEI/players/old/Steve.dat")));
        assertFalse(PlayerFileGuard.isPlayerFile(file(BackupCandidates.OVERWORLD, "logisticspipes/routers.dat")));
        assertFalse(PlayerFileGuard.isPlayerFile(file(BackupCandidates.OVERWORLD, "logisticspipes/other/a.info")));
        assertFalse(PlayerFileGuard.isPlayerFile(file("DIM7", "NEI/players/Steve.dat")));
    }

    @Test
    public void onPlayerSave_CopiesThePlayersFilesByIdAndNameBeforeTheWrite() throws IOException {
        WorldFile dat = write("playerdata/" + id + ".dat");
        WorldFile baubles = write("playerdata/steve.baub");
        WorldFile stats = write("stats/" + id + ".json");
        WorldFile other = write("playerdata/Alex.baub");
        start();

        PlayerFileGuard.onPlayerSave(id, "Steve");
        long staged = spool.length();
        assertEquals(3, guard.copiedBeforeWrite());
        PlayerFileGuard.onPlayerSave(id, "Steve");
        assertEquals("staged files count once", 3, guard.copiedBeforeWrite());
        for (WorldFile file : new WorldFile[] { dat, baubles, stats, other }) {
            Files.write(file.backing().toPath(), new byte[] { 99 });
        }

        assertSpooled(dat, original(dat));
        assertSpooled(baubles, original(baubles));
        assertSpooled(stats, original(stats));
        assertEquals("staged files aren't copied again", staged, spool.length());
        assertSpooled(other, new byte[] { 99 });
    }

    @Test
    public void onPlayerSave_WithOnlyAName_CopiesTheFilesNamedAfterThePlayer() throws IOException {
        WorldFile nei = write("NEI/players/Steve.dat");
        WorldFile dat = write("playerdata/" + id + ".dat");
        start();

        PlayerFileGuard.onPlayerSave(null, "Steve");
        long staged = spool.length();
        Files.write(nei.backing().toPath(), new byte[] { 99 });
        Files.write(dat.backing().toPath(), new byte[] { 99 });

        assertSpooled(nei, original(nei));
        assertEquals(staged, spool.length());
        assertSpooled(dat, new byte[] { 99 });
    }

    @Test
    public void entry_WhenTheWorkerCopiedFirst_TheSaveCopiesNothing() throws IOException {
        WorldFile dat = write("playerdata/" + id + ".dat");
        start();

        assertSpooled(dat, original(dat));
        long length = spool.length();
        PlayerFileGuard.onPlayerSave(id, "Steve");
        assertEquals(length, spool.length());
        assertEquals(0, guard.copiedBeforeWrite());
    }

    @Test
    public void entry_WhenTheFileWasDeleted_ThrowsNoSuchFileAndOthersStillCopy() throws IOException {
        WorldFile missing = write("playerdata/" + id + ".dat");
        WorldFile baubles = write("playerdata/Steve.baub");
        Files.delete(missing.backing().toPath());
        start();

        PlayerFileGuard.onPlayerSave(id, "Steve");

        assertThrows(NoSuchFileException.class, () -> guard.entry(missing));
        assertSpooled(baubles, original(baubles));
    }

    @Test
    public void entry_WhenTheFileIsBackAfterASaveFoundItMissing_CopiesIt() throws IOException {
        WorldFile dat = write("playerdata/" + id + ".dat");
        Path replacing = dat.backing().toPath().resolveSibling("replacing");
        Files.move(dat.backing().toPath(), replacing);
        start();

        // Caught between the delete and the rename of a replacement
        PlayerFileGuard.onPlayerSave(id, "Steve");
        Files.move(replacing, dat.backing().toPath());

        assertSpooled(dat, original(dat));
    }

    @Test
    public void entry_WhenTheCopyWasRetried_PointsAtTheLastCopy() throws IOException {
        WorldFile dat = write("playerdata/" + id + ".dat");
        WorldFile baubles = write("playerdata/Steve.baub");
        // Changed since it was listed: the first copy is rejected before it reaches the spool
        Files.write(dat.backing().toPath(), new byte[100_000]);
        dat.listedModified = dat.backing().lastModified() - 10_000;
        start();

        assertSpooled(dat, new byte[100_000]);
        assertEquals(3 + 100_000, spool.length());
        assertSpooled(baubles, original(baubles));
    }

    @Test
    public void entry_ForOtherFiles_IsNull() throws IOException {
        start();
        assertNull(guard.entry(file(BackupCandidates.OVERWORLD, "level.dat")));
    }

    @Test
    public void close_StopsTheHooks() throws IOException {
        write("playerdata/" + id + ".dat");
        start();
        guard.close();
        long length = spool.length();
        PlayerFileGuard.onPlayerSave(id, "Steve");
        // A save that found the guard just before it closed
        guard.stagePlayer(id, "Steve");
        assertEquals(length, spool.length());
    }

    @Test
    public void entry_WhileReadingSlowly_DoesNotHoldUpOtherPlayersSaves() throws Exception {
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        UUID slowId = UUID.randomUUID();
        String slowPath = "playerdata/" + slowId + ".dat";
        File slowBacking = new File(world, slowPath) {

            @Override
            public Path toPath() {
                for (StackTraceElement frame : new Throwable().getStackTrace()) {
                    if (!frame.getMethodName().equals("copySnapshotFile")) continue;
                    reading.countDown();
                    try {
                        release.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    break;
                }
                return super.toPath();
            }
        };
        Files.createDirectories(slowBacking.getParentFile().toPath());
        Files.write(slowBacking.toPath(), new byte[] { 1 });
        WorldFile slow = new WorldFile(BackupCandidates.OVERWORLD, slowPath, slowBacking, WorldFile.Kind.MISC);
        files.add(slow);
        WorldFile dat = write("playerdata/" + id + ".dat");
        start();

        ExecutorService worker = Executors.newSingleThreadExecutor();
        ExecutorService server = Executors.newSingleThreadExecutor();
        try {
            Future<BackupRoutine.SpoolEntry> archived = worker.submit(() -> guard.entry(slow));
            assertTrue(reading.await(5, TimeUnit.SECONDS));

            server.submit(() -> PlayerFileGuard.onPlayerSave(id, "Steve")).get(5, TimeUnit.SECONDS);
            release.countDown();

            assertNotNull(archived.get(5, TimeUnit.SECONDS));
            assertSpooled(dat, original(dat));
            assertSpooled(slow, new byte[] { 1 });
        } finally {
            release.countDown();
            worker.shutdownNow();
            server.shutdownNow();
        }
    }

    private void start() throws IOException {
        guard = new PlayerFileGuard(spool, files);
        PlayerFileGuard.activate(guard);
    }

    private WorldFile write(String path) throws IOException {
        WorldFile file = file(BackupCandidates.OVERWORLD, path);
        Files.createDirectories(file.backing().getParentFile().toPath());
        Files.write(file.backing().toPath(), original(file));
        files.add(file);
        return file;
    }

    private WorldFile file(String dimension, String path) {
        return dimension == null ? new WorldFile(path, new File(world, path), WorldFile.Kind.MISC)
                : WorldFile.from(dimension, world, path);
    }

    private static byte[] original(WorldFile file) {
        return file.relativePath().getBytes(StandardCharsets.UTF_8);
    }

    private void assertSpooled(WorldFile file, byte[] expected) throws IOException {
        BackupRoutine.SpoolEntry entry = guard.entry(file);
        assertNotNull(entry);
        assertEquals(expected.length, entry.entry.getSize());
        byte[] actual = new byte[expected.length];
        try (RandomAccessFile input = new RandomAccessFile(spool, "r")) {
            input.seek(entry.offset);
            input.readFully(actual);
        }
        assertArrayEquals(expected, actual);
    }
}
