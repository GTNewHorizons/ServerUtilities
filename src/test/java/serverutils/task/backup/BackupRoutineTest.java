package serverutils.task.backup;

import static org.junit.Assert.*;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.ChunkCoordIntPair;
import net.minecraft.world.MinecraftException;
import net.minecraft.world.WorldProvider;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.storage.AnvilChunkLoader;
import net.minecraft.world.chunk.storage.RegionFileCache;
import net.minecraft.world.gen.ChunkProviderServer;
import net.minecraft.world.storage.ThreadedFileIOBase;
import net.minecraftforge.common.DimensionManager;

import org.apache.commons.io.IOUtils;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;

import serverutils.ServerUtilities;
import serverutils.ServerUtilitiesConfig;
import serverutils.lib.math.ChunkDimPos;
import serverutils.lib.util.FileUtils;
import serverutils.lib.util.WorldRegion;
import serverutils.lib.util.compression.CommonsCompressor;
import serverutils.lib.util.compression.ICompress;
import serverutils.lib.util.compression.LegacyCompressor;

public class BackupRoutineTest extends BackupFixtures.Tests {

    private BackupRoutine routine;
    private ICompress compressor;
    private BackupRoutine.Options options;

    @Before
    public void beforeEach() {
        testSetup();
        // Tests assert on what is left in the shared temp folder, so start from an empty one.
        BackupRoutine.deleteAbandonedTempFolders();
        compressor = mock(ICompress.class);

        when(universe.getUUID()).thenReturn(BackupFixtures.UUID);

        options = BackupRoutine.Options.fromConfig();
        options.backupsDirectory = backups;
        routine = new BackupRoutine(universe, options, () -> compressor);
    }

    @After
    public void afterEach() {
        testReset();
    }

    @Test
    public void verifyBackupName_WhenNameTaken_RequiresOverwrite() throws IOException {
        Files.write(new File(backups, "taken.zip").toPath(), new byte[] { 1 });
        options.customName = "taken";

        assertThrows(IllegalArgumentException.class, routine::verifyBackupName);
    }

    @Test
    public void verifyBackupName_WhenOverwritingTakenName_Accepts() throws IOException {
        Files.write(new File(backups, "taken.zip").toPath(), new byte[] { 1 });
        options.customName = "taken";
        options.overwrite = true;

        routine.verifyBackupName();
    }

    @Test
    public void verifyBackupName_WhenOverwriteWithoutName_Throws() {
        options.overwrite = true;

        assertThrows(IllegalArgumentException.class, routine::verifyBackupName);
    }

    @Test
    public void save_AutomaticBackupName_NeverConflicts() {
        Set<String> usedNames = new HashSet<>();

        for (int i = 0; i < 50; i++) {
            BackupResult.Save result = routine.save();
            String name = result.destination.getName();
            assertTrue(ArchiveStore.LEGACY_NAME.matcher(name).matches());
            assertTrue(usedNames.add(name));
        }
    }

    @Test
    public void save_AutomaticBackupName_MatchesMetadataCreationTime() throws IOException {
        routine = new BackupRoutine(universe, options);
        BackupResult.Save result = routine.save();
        File destination = result.destination;
        ArchiveEntry entry = ArchiveStore.read(destination, FileUtils.getSize(destination));
        LocalDateTime time = LocalDateTime
                .parse(destination.getName().replace(".zip", ""), BackupRoutine.DATE_FORMATTER);
        // files were never saved in millis, metadata is- so divide by 1,000 to match precision (to second)
        assertEquals(entry.createdAt() / 1000, time.atZone(ZoneId.systemDefault()).toEpochSecond());
    }

    @Test
    public void save_WhenPreroutineFails_RestoresWorldState() throws MinecraftException {
        WorldServer worldServer = server.worldServers[0];
        worldServer.levelSaving = true;
        Exception exception = new MinecraftException("An error occurred");
        doThrow(exception).when(worldServer).saveAllChunks(true, null);

        BackupResult.Save result = routine.save();
        assertEquals(exception, result.error);

        assertFalse(BackupRoutine.isWorldSavingSuspended());
        assertTrue(worldServer.levelSaving);
    }

    @Test
    public void save_AfterAutosave_SkipsThePlayerAndWorldSaves() throws MinecraftException {
        WorldServer worldServer = server.worldServers[0];
        routine.startAfterAutosave();

        BackupResult.Save result = routine.save();

        assertNull(result.error);
        verify(server.getConfigurationManager(), never()).saveAllPlayerData();
        verify(worldServer, never()).saveAllChunks(anyBoolean(), any());
        verify(worldServer).checkSessionLock();
    }

    @Test
    public void save_WhenUniverseFails_ThrowsException() throws IOException {
        IOException exception = new IOException("An error occurred");
        doThrow(exception).when(universe).saveForBackup();

        BackupResult.Save result = routine.save();
        assertEquals(exception, result.error);

        assertFalse(BackupRoutine.isWorldSavingSuspended());
    }

    @Test
    public void optionalSaverPropagatesFailuresAndAllowsOlderVersions() throws Exception {
        CompatibleSaver saver = CompatibleSaver.INSTANCE;
        try {
            saver.failure = null;
            BackupRoutine.flushWorldDataSaver(CompatibleSaver.class);
            IOException diskError = new IOException("disk failure");
            saver.failure = diskError;
            assertSame(
                    diskError,
                    assertThrows(IOException.class, () -> BackupRoutine.flushWorldDataSaver(CompatibleSaver.class)));
            saver.failure = new InterruptedException("cancelled");
            assertThrows(InterruptedException.class, () -> BackupRoutine.flushWorldDataSaver(CompatibleSaver.class));
            BackupRoutine.flushWorldDataSaver(Object.class); // Older saver has no flush API.
        } finally {
            saver.failure = null;
        }
    }

    @Test
    public void flushChunkSaves_DrainsStrandedWorkWithoutResumingSaving() throws Exception {
        WorldServer worldServer = mock(WorldServer.class);
        worldServer.levelSaving = true;
        worldServer.theChunkProviderServer = mock(ChunkProviderServer.class);
        File regionRoot = FileUtils.ensureExists(new File(build, "stranded"));
        StallingLoader loader = new StallingLoader(regionRoot);
        doAnswer(invocation -> {
            // Off the server thread, turning saving back on would let the server save meanwhile
            assertTrue(worldServer.levelSaving);
            loader.saveExtraData();
            return null;
        }).when(worldServer.theChunkProviderServer).saveExtraData();

        try {
            // Chunk 1 is queued after the IO thread found the loader idle, so only saveChunkData can drain it.
            loader.enqueue(0);
            try {
                assertTrue(loader.idle.await(10, TimeUnit.SECONDS));
                loader.enqueue(1);
            } finally {
                loader.release.countDown();
            }

            BackupRoutine.flushChunkSaves(new WorldServer[] { null, worldServer });

            assertTrue(worldServer.levelSaving);
            try (DataInputStream in = RegionFileCache.getChunkInputStream(regionRoot, 1, 0)) {
                assertNotNull("Stranded chunk must reach disk", in);
                assertEquals(1, CompressedStreamTools.read(in).getInteger("value"));
            }
        } finally {
            loader.release.countDown();
            RegionFileCache.clearRegionFileReferences();
        }
    }

    @Test
    public void flushChunkSaves_WhenFlushFails_Throws() {
        WorldServer worldServer = mock(WorldServer.class);
        worldServer.levelSaving = true;
        worldServer.theChunkProviderServer = mock(ChunkProviderServer.class);
        doThrow(new IllegalStateException("flush failed")).when(worldServer.theChunkProviderServer).saveExtraData();

        assertThrows(
                IllegalStateException.class,
                () -> BackupRoutine.flushChunkSaves(new WorldServer[] { worldServer }));
        assertTrue(worldServer.levelSaving);
    }

    @Test
    public void claimOnly_KeepsMiscFiles() throws IOException {
        routine = new BackupRoutine(universe, options);
        options.onlyClaimed = true;
        BackupResult.Save result = routine.save();
        try (ZipFile zip = new ZipFile(result.destination)) {
            assertNotNull(zip.getEntry(FileUtils.getRelativePath(new File(world, "level.dat"))));
        }
    }

    @Test
    public void claimOnly_DropsUnclaimedRegions() throws Exception {
        routine = new BackupRoutine(universe, options);
        WorldFile claimed = WorldFile.from(BackupCandidates.OVERWORLD, world, "region/r.0.0.mca");
        WorldFile unclaimed = WorldFile.from(BackupCandidates.OVERWORLD, world, "region/r.1.1.mca");

        writeToRegion(claimed, 0, 0, "test");
        writeToRegion(unclaimed, 0, 0, "test");
        String[] claimedPalettized = { "r.-1.2", "z.-1.0.2", "z.-1.-3.2" };
        String[] unclaimedPalettized = { "r.2.-1", "z.2.0.-1", "z.0.-1.2" };
        for (String[] names : new String[][] { claimedPalettized, unclaimedPalettized }) {
            for (String name : names) Files.write(palettizedFile(name).backing().toPath(), name.getBytes());
        }

        claim(new ChunkDimPos(0, 0, 0), new ChunkDimPos(-1, 64, 0));

        options.onlyClaimed = true;
        options.writeOnlyClaimedChunks = true;

        BackupResult.Save result = routine.save();
        try (ZipFile zip = new ZipFile(result.destination)) {
            assertNotNull(zip.getEntry(claimed.runtimeRelativePath()));
            assertNull(zip.getEntry(unclaimed.runtimeRelativePath()));
            // Only Palettized can trim its files, and it isn't loaded here
            for (String name : claimedPalettized) assertArchivedUnchanged(zip, palettizedFile(name));
            for (String name : unclaimedPalettized) {
                assertNull(name, zip.getEntry(palettizedFile(name).runtimeRelativePath()));
            }
        }
    }

    @Test
    public void claimOnly_WhenChunkOnlyCopy_TrimsRegionToClaimedChunks() throws IOException {
        options.writeOnlyClaimedChunks = true;
        options.onlyClaimed = true;
        routine = new BackupRoutine(universe, options);

        WorldFile region = WorldFile.from(BackupCandidates.OVERWORLD, world, "region/r.0.0.mca");
        WorldFile unclaimed = WorldFile.from(BackupCandidates.OVERWORLD, world, "region/r.1.1.mca");

        writeToRegion(region, 0, 0, "test0.0");
        writeToRegion(unclaimed, 0, 0, "test0.0");
        writeToRegion(region, 1, 1, "test1.1");

        claim(new ChunkDimPos(0, 0, 0));

        BackupResult.Save result = routine.save();
        try (ZipFile zip = new ZipFile(result.destination)) {
            ZipEntry regionEntry = zip.getEntry(region.runtimeRelativePath());
            assertNotNull(regionEntry);

            try (WorldRegion checkedRegion = uncompressRegion(zip, regionEntry, BackupCandidates.OVERWORLD)) {
                checkedRegion.read(0, 0, tag -> assertEquals("test0.0", tag.getString("value")));
                checkedRegion.read(1, 1, tag -> assertNull(tag.getString("value")));
            }

            ZipEntry unclaimedEntry = zip.getEntry(unclaimed.runtimeRelativePath());
            assertNull(unclaimedEntry);
        }
    }

    @Test
    public void claimOnly_WhenCopyFullRegion_SavesEntireRegionWithClaim() throws IOException {
        options.writeOnlyClaimedChunks = false;
        options.onlyClaimed = true;
        routine = new BackupRoutine(universe, options);

        WorldFile region1 = WorldFile.from(BackupCandidates.OVERWORLD, world, "region/r.0.0.mca");
        WorldFile region2 = WorldFile.from(BackupCandidates.OVERWORLD, world, "region/r.1.1.mca");

        writeToRegion(region1, 0, 0, "test0.0");
        writeToRegion(region2, 0, 0, "test0.0");
        writeToRegion(region1, 1, 1, "test1.1");

        claim(new ChunkDimPos(0, 0, 0), new ChunkDimPos(1 << 5, 1 << 5, 0));

        BackupResult.Save result = routine.save();
        try (ZipFile zip = new ZipFile(result.destination)) {
            ZipEntry region1Entry = zip.getEntry(region1.runtimeRelativePath());
            assertNotNull(region1Entry);

            try (WorldRegion checkedRegion1 = uncompressRegion(zip, region1Entry, BackupCandidates.OVERWORLD)) {
                checkedRegion1.read(0, 0, tag -> assertEquals("test0.0", tag.getString("value")));
                checkedRegion1.read(1, 1, tag -> assertEquals("test1.1", tag.getString("value")));
            }

            ZipEntry region2Entry = zip.getEntry(region2.runtimeRelativePath());
            assertNotNull(region2Entry);

            try (WorldRegion checkedRegion2 = uncompressRegion(zip, region2Entry, BackupCandidates.OVERWORLD)) {
                checkedRegion2.read(0, 0, tag -> assertEquals("test0.0", tag.getString("value")));
            }
        }
    }

    @Test
    public void claimOnly_NumberedDimension_MatchesDimFolder() throws IOException {
        options.writeOnlyClaimedChunks = true;
        options.onlyClaimed = true;
        routine = new BackupRoutine(universe, options);

        WorldFile claimed = worldFile("DIM7", "region/r.-1.-1.mca");
        WorldFile unclaimed = worldFile("DIM7", "region/r.0.0.mca");

        writeToRegion(claimed, 31, 31, "claimed");
        writeToRegion(claimed, 30, 31, "unclaimed");
        writeToRegion(unclaimed, 0, 0, "unclaimed");

        claim(new ChunkDimPos(-1, -1, 7));

        BackupResult.Save result = saveWithDimensionFolder(7, "DIM7");
        try (ZipFile zip = new ZipFile(result.destination)) {
            assertEquals("claimed", readValue(zip, claimed, 31, 31));
            assertNull(readValue(zip, claimed, 30, 31));
            assertNull(zip.getEntry(unclaimed.runtimeRelativePath()));
        }
    }

    @Test
    public void claimOnly_RegisteredNumberedDimensionWithoutClaims_DropsRegions() throws IOException {
        options.onlyClaimed = true;
        routine = new BackupRoutine(universe, options);

        WorldFile region = worldFile("DIM9", "region/r.0.0.mca");
        writeToRegion(region, 0, 0, "unclaimed");

        claim(new ChunkDimPos(0, 0, 0));

        BackupResult.Save result = saveWithDimensionFolder(9, "DIM9");
        try (ZipFile zip = new ZipFile(result.destination)) {
            assertNull(zip.getEntry(region.runtimeRelativePath()));
        }
    }

    @Test
    public void claimOnly_UnregisteredNumberedDimension_CopiedUnchanged() throws IOException {
        options.onlyClaimed = true;
        routine = new BackupRoutine(universe, options);

        WorldFile region = worldFile("DIM9", "region/r.0.0.mca");
        writeToRegion(region, 0, 0, "uninstalled");

        claim(new ChunkDimPos(0, 0, 0));

        BackupResult.Save result = routine.save();
        try (ZipFile zip = new ZipFile(result.destination)) {
            assertArchivedUnchanged(zip, region);
        }
    }

    @Test
    public void claimOnly_ClaimInUnregisteredDimension_CopiedUnchanged() throws IOException {
        options.writeOnlyClaimedChunks = true;
        options.onlyClaimed = true;
        routine = new BackupRoutine(universe, options);

        WorldFile claimed = worldFile("DIM7", "region/r.-1.-1.mca");
        WorldFile unclaimed = worldFile("DIM7", "region/r.0.0.mca");
        writeToRegion(claimed, 31, 31, "claimed");
        writeToRegion(claimed, 30, 31, "unclaimed");
        writeToRegion(unclaimed, 0, 0, "unclaimed");

        // Claims outlive an uninstalled dimension, and must not make its folder look known
        claim(new ChunkDimPos(-1, -1, 7));

        BackupResult.Save result = routine.save();
        try (ZipFile zip = new ZipFile(result.destination)) {
            assertArchivedUnchanged(zip, claimed);
            assertArchivedUnchanged(zip, unclaimed);
        }
    }

    @Test
    public void claimOnly_UnknownDimensionFolder_CopiedUnchanged() throws IOException {
        options.writeOnlyClaimedChunks = true;
        options.onlyClaimed = true;
        routine = new BackupRoutine(universe, options);

        WorldFile custom = worldFile("custom-moon", "region/r.-1.-1.mca");
        WorldFile removed = worldFile("removed-mod", "region/r.0.0.mca");
        writeToRegion(custom, 31, 31, "custom");
        writeToRegion(custom, 30, 31, "unclaimed");
        writeToRegion(removed, 0, 0, "removed");

        claim(new ChunkDimPos(-1, -1, 8));

        BackupResult.Save result = routine.save();
        try (ZipFile zip = new ZipFile(result.destination)) {
            assertArchivedUnchanged(zip, custom);
            assertArchivedUnchanged(zip, removed);
        }
    }

    @Test
    public void claimOnly_RegisteredCustomSaveFolder_TrimmedToClaims() throws IOException {
        options.writeOnlyClaimedChunks = true;
        options.onlyClaimed = true;
        routine = new BackupRoutine(universe, options);

        WorldFile claimed = worldFile("custom-moon", "region/r.-1.-1.mca");
        WorldFile unclaimed = worldFile("custom-moon", "region/r.0.0.mca");
        writeToRegion(claimed, 31, 31, "claimed");
        writeToRegion(claimed, 30, 31, "unclaimed");
        writeToRegion(unclaimed, 0, 0, "unclaimed");

        claim(new ChunkDimPos(-1, -1, 8));

        BackupResult.Save result = saveWithDimensionFolder(8, "custom-moon");
        try (ZipFile zip = new ZipFile(result.destination)) {
            assertEquals("claimed", readValue(zip, claimed, 31, 31));
            assertNull(readValue(zip, claimed, 30, 31));
            assertNull(zip.getEntry(unclaimed.runtimeRelativePath()));
        }
    }

    @Test
    public void claimOnly_RegisteredCustomSaveFolderWithoutClaims_DropsRegions() throws IOException {
        options.onlyClaimed = true;
        routine = new BackupRoutine(universe, options);

        WorldFile region = worldFile("custom-moon", "region/r.0.0.mca");
        writeToRegion(region, 0, 0, "unclaimed");

        claim(new ChunkDimPos(0, 0, 0));

        BackupResult.Save result = saveWithDimensionFolder(8, "custom-moon");
        try (ZipFile zip = new ZipFile(result.destination)) {
            assertNull(zip.getEntry(region.runtimeRelativePath()));
        }
    }

    private BackupResult.Save saveWithDimensionFolder(int dimension, String folder) {
        WorldProvider provider = mock(WorldProvider.class);
        when(provider.getSaveFolder()).thenReturn(folder);
        try (MockedStatic<DimensionManager> dimensions = mockStatic(DimensionManager.class)) {
            dimensions.when(DimensionManager::getStaticDimensionIDs).thenReturn(new Integer[] { dimension });
            dimensions.when(() -> DimensionManager.createProviderFor(dimension)).thenReturn(provider);
            return routine.save();
        }
    }

    @Test
    public void claimOnly_NestedRegionFolder_CopiedUnchanged() throws IOException {
        options.writeOnlyClaimedChunks = true;
        options.onlyClaimed = true;
        routine = new BackupRoutine(universe, options);

        WorldFile nested = worldFile(BackupCandidates.OVERWORLD, "region/unowned/r.0.0.mca");
        writeToRegion(nested, 0, 0, "nested");
        writeToRegion(nested, 1, 1, "unclaimed");
        assertEquals(WorldFile.Kind.MISC, nested.kind());

        claim(new ChunkDimPos(0, 0, 0));

        BackupResult.Save result = routine.save();
        try (ZipFile zip = new ZipFile(result.destination)) {
            assertArchivedUnchanged(zip, nested);
        }
    }

    @Test
    public void claimOnly_MalformedRegion_CopiedUnchangedAndSourceUntouched() throws IOException {
        options.writeOnlyClaimedChunks = true;
        options.onlyClaimed = true;
        routine = new BackupRoutine(universe, options);

        WorldFile malformed = worldFile(BackupCandidates.OVERWORLD, "region/r.2.0.mca");
        FileUtils.ensureExists(malformed.backing().getParentFile());
        claim(new ChunkDimPos(64, 0, 0));

        // Empty, a header with no sector table, and a size that is not sector aligned
        for (int size : new int[] { 0, 4096, 8193 }) {
            byte[] original = new byte[size];
            Arrays.fill(original, (byte) 42);
            Files.write(malformed.backing().toPath(), original);

            BackupResult.Save result = routine.save();
            assertArrayEquals(
                    "source modified at size " + size,
                    original,
                    Files.readAllBytes(malformed.backing().toPath()));
            try (ZipFile zip = new ZipFile(result.destination)) {
                assertArchivedUnchanged(zip, malformed);
            }
        }
    }

    @Test
    public void claimOnly_NoClaims_OmitsNumberedDimensionRegions() throws IOException {
        options.onlyClaimed = true;
        routine = new BackupRoutine(universe, options);

        WorldFile overworld = worldFile(BackupCandidates.OVERWORLD, "region/r.0.0.mca");
        WorldFile dim7 = worldFile("DIM7", "region/r.0.0.mca");
        WorldFile custom = worldFile("custom-moon", "region/r.0.0.mca");
        writeToRegion(overworld, 0, 0, "overworld");
        writeToRegion(dim7, 0, 0, "dim7");
        writeToRegion(custom, 0, 0, "custom");

        claim();

        BackupResult.Save result = saveWithDimensionFolder(7, "DIM7");
        try (ZipFile zip = new ZipFile(result.destination)) {
            assertNotNull(zip.getEntry(FileUtils.getRelativePath(new File(world, "level.dat"))));
            assertNull(zip.getEntry(overworld.runtimeRelativePath()));
            assertNull(zip.getEntry(dim7.runtimeRelativePath()));
            assertArchivedUnchanged(zip, custom);
        }
    }

    @Test
    public void snapshotFiles_ShouldCopyFileOnMainThreadBeforeSave() throws Exception {
        options.snapshotMetaFiles = true;
        options.useSeparateThread = true;
        File metadataFile = new File(world, "level.dat");

        long currentThreadId = Thread.currentThread().getId();

        BackupCandidates candidateMock = mock(BackupCandidates.class);
        when(candidateMock.getFiles(any(Predicate.class))).thenAnswer(invocation -> {
            // assert that the thread reading the files is on the calling thread (main thread)
            long threadId = Thread.currentThread().getId();
            assertEquals(currentThreadId, threadId);
            return Collections.singletonList(WorldFile.from(BackupCandidates.OVERWORLD, world, metadataFile));
        });
        when(candidateMock.getFiles())
                .thenReturn(Collections.singletonList(WorldFile.from(BackupCandidates.OVERWORLD, world, metadataFile)));

        ExecutorService otherThread = Executors.newSingleThreadExecutor();

        verifyInSnapshot(() -> {
            // this code runs in the main routine of BackupRoutine and thus should have a different thread id
            assertNotEquals(currentThreadId, Thread.currentThread().getId());
            return Collections.singletonList(metadataFile);
        });

        BackupResult.Save result;
        try (MockedStatic<BackupCandidates> candidates = mockStatic(BackupCandidates.class)) {
            candidates.when(() -> BackupCandidates.scanWorld(eq(world), eq(backups), anyBoolean(), any(), any()))
                    .thenReturn(candidateMock);
            result = routine.save(otherThread).get(5, TimeUnit.SECONDS);
        } finally {
            otherThread.shutdown();
        }

        assertNull(result.error);
    }

    @Test
    public void snapshotFiles_AdditionalFilesAreScannedOffTheMainThread() throws Exception {
        options.snapshotMetaFiles = true;
        options.useSeparateThread = true;
        File extra = new File(build, "additional/extra.dat");
        FileUtils.ensureExists(extra.getParentFile());
        Files.write(extra.toPath(), new byte[] { 1 });
        options.additionalBackupFiles = Collections.singletonList(FileUtils.getRelativePath(extra));

        long currentThreadId = Thread.currentThread().getId();
        List<Long> scanThreads = new ArrayList<>();
        BackupCandidates candidateMock = mock(BackupCandidates.class);
        doAnswer(call -> scanThreads.add(Thread.currentThread().getId())).when(candidateMock).addFile(any());
        when(candidateMock.getFiles())
                .thenReturn(Collections.singletonList(WorldFile.from(BackupCandidates.OVERWORLD, world, levelDat())));

        ExecutorService otherThread = Executors.newSingleThreadExecutor();
        BackupResult.Save result;
        try (MockedStatic<BackupCandidates> candidates = mockStatic(BackupCandidates.class)) {
            candidates.when(() -> BackupCandidates.scanWorld(eq(world), eq(backups), anyBoolean(), any(), any()))
                    .thenReturn(candidateMock);
            result = routine.save(otherThread).get(5, TimeUnit.SECONDS);
        } finally {
            otherThread.shutdown();
        }

        assertNull(result.error);
        assertEquals(1, scanThreads.size());
        assertNotEquals(Long.valueOf(currentThreadId), scanThreads.get(0));
    }

    @Test
    public void snapshotFiles_WhenFileChangesDuringCopy_FailsBackup() throws Exception {
        options.snapshotMetaFiles = true;

        File changing = new File(world, "level.dat") {

            private boolean read;

            @Override
            public long lastModified() {
                long modified = super.lastModified();
                if (!read) {
                    read = true;
                    return modified;
                }
                return modified + 1000;
            }
        };

        mockCandidates(changing);
        BackupResult.Save result = routine.save();

        assertTrue(result.error instanceof IOException);
        assertTrue(result.error.getMessage().startsWith("File changed during backup snapshot"));
        assertNull(result.destination);
        assertNoTempFolders(null);
        assertFalse(BackupRoutine.isWorldSavingSuspended());
        verify(compressor, times(0)).addFileToArchive(any(), any());
        verify(compressor, times(0)).addStreamToArchive(any(), any());
    }

    @Test
    public void captureFile_WhenRewrittenWithSameLengthDuringCopy_NeverKeepsMixedBytes() throws Exception {
        File payload = new File(world, "player.dat");
        for (boolean listed : new boolean[] { true, false }) {
            Files.write(payload.toPath(), new byte[] { 1, 1, 1 });
            WorldFile file = WorldFile.from(BackupCandidates.OVERWORLD, world, payload);
            // What a directory listing would have recorded
            if (listed) file.listedModified = Files.getLastModifiedTime(payload.toPath()).toMillis();

            ByteArrayOutputStream spool = new ByteArrayOutputStream();
            OutputStream output = new OutputStream() {

                private boolean changed;

                @Override
                public void write(int value) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public void write(byte[] bytes, int offset, int length) throws IOException {
                    spool.write(bytes, offset, length);
                    if (changed) return;
                    changed = true;
                    // Same length, so neither the size check nor the checksum can notice
                    Files.write(payload.toPath(), new byte[] { 9, 9, 9 });
                    assertTrue(payload.setLastModified(payload.lastModified() + 5000));
                }
            };

            ZipEntry captured = new ZipEntry("player.dat");
            if (!listed) {
                // The time was read just before the copy, so the change happened during it
                assertThrows(IOException.class, () -> BackupRoutine.captureFile(file, captured, output, new byte[1]));
                continue;
            }

            // Changed since the listing: copied again, and the entry describes the clean second copy
            long appended = BackupRoutine.captureFile(file, captured, output, new byte[1]);
            assertEquals(6, appended);
            assertArrayEquals(new byte[] { 1, 9, 9, 9, 9, 9 }, spool.toByteArray());
            assertEquals(3, captured.getSize());
            CRC32 expected = new CRC32();
            expected.update(new byte[] { 9, 9, 9 });
            assertEquals(expected.getValue(), captured.getCrc());
        }
    }

    @Test
    public void copySnapshotFile_WhenFileChangesDuringCopyOrIsMissing_Throws() throws Exception {
        File payload = new File(world, "player.dat");
        // Shrinks to 1 byte, grows to 8 bytes, or is gone before the copy starts
        for (int size : new int[] { 1, 8, -1 }) {
            Files.write(payload.toPath(), new byte[] { 1, 2, 3 });
            if (size < 0) Files.delete(payload.toPath());
            OutputStream output = new OutputStream() {

                private boolean changed;

                @Override
                public void write(int value) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public void write(byte[] bytes, int offset, int length) throws IOException {
                    if (changed) return;
                    changed = true;
                    try (RandomAccessFile writer = new RandomAccessFile(payload, "rw")) {
                        writer.setLength(size);
                    }
                }
            };

            IOException failure = assertThrows(
                    "size " + size,
                    IOException.class,
                    () -> BackupRoutine.copySnapshotFile(payload, new ZipEntry("player.dat"), output, new byte[1]));
            if (size == 1) assertEquals("File shrank during backup snapshot: " + payload, failure.getMessage());
        }
    }

    @Test
    public void snapshotFiles_WhenFileIsDeleted_LeavesItOutAndReportsIt() throws IOException {
        File deleted = new File(world, "deleted.dat") {

            @Override
            public long lastModified() {
                long lastModified = super.lastModified();
                FileUtils.delete(this);
                return lastModified;
            }
        };

        Files.write(deleted.toPath(), new byte[] { 1 });
        mockCandidates(deleted, levelDat());
        BackupResult.Save result = routine.save();

        assertNull(result.error);
        assertEquals(Collections.singletonList(FileUtils.getRelativePath(deleted)), result.deletedFiles);
        assertNoTempFolders(null);
        assertFalse(BackupRoutine.isWorldSavingSuspended());
        verify(compressor, times(0)).addFileToArchive(any(), eq(FileUtils.getRelativePath(deleted)));
        verify(compressor, times(0)).addStreamToArchive(
                any(),
                argThat(entry -> entry.getName().equals(FileUtils.getRelativePath(deleted))));
    }

    @Test
    public void save_WhenLevelDatIsDeletedWithoutLevelDatOld_FailsWithoutPublishing() throws IOException {
        File level = new File(world, "level.dat") {

            @Override
            public long lastModified() {
                long lastModified = super.lastModified();
                FileUtils.delete(this);
                return lastModified;
            }
        };
        Instant lastSuccess = BackupRoutine.getLastSuccessTime();
        mockCandidates(level);

        BackupResult.Save result = new BackupRoutine(universe, options, CommonsCompressor::new).save();

        assertNotNull("A backup without level.dat or level.dat_old can't be restored", result.error);
        assertTrue(result.destination == null || !result.destination.exists());
        assertNoTempFolders(null);
        assertEquals(lastSuccess, BackupRoutine.getLastSuccessTime());
        assertFalse(BackupRoutine.isWorldSavingSuspended());
    }

    @Test
    public void save_WhenLevelDatIsDeletedAndLevelDatOldIsEmpty_FailsWithoutPublishing() throws IOException {
        File level = new File(world, "level.dat") {

            @Override
            public long lastModified() {
                long lastModified = super.lastModified();
                FileUtils.delete(this);
                return lastModified;
            }
        };
        File old = new File(world, "level.dat_old");
        Files.write(old.toPath(), new byte[0]);
        Instant lastSuccess = BackupRoutine.getLastSuccessTime();
        mockCandidates(level, old);

        BackupResult.Save result = new BackupRoutine(universe, options, CommonsCompressor::new).save();

        assertNotNull("Restoring skips an empty level.dat_old", result.error);
        assertTrue(result.destination == null || !result.destination.exists());
        assertNoTempFolders(null);
        assertEquals(lastSuccess, BackupRoutine.getLastSuccessTime());
    }

    @Test
    public void save_WhenLevelDatIsDeletedButLevelDatOldIsBackedUp_Succeeds() throws IOException {
        File level = new File(world, "level.dat") {

            @Override
            public long lastModified() {
                long lastModified = super.lastModified();
                FileUtils.delete(this);
                return lastModified;
            }
        };
        File old = new File(world, "level.dat_old");
        Files.write(old.toPath(), new byte[] { 2 });
        mockCandidates(level, old);

        BackupResult.Save result = new BackupRoutine(universe, options, CommonsCompressor::new).save();

        assertNull(result.error);
        assertEquals(Collections.singletonList(FileUtils.getRelativePath(level)), result.deletedFiles);
        try (ZipFile zip = new ZipFile(result.destination)) {
            assertNull(zip.getEntry(FileUtils.getRelativePath(level)));
            assertArchived(zip, "level.dat_old", "level.dat_old", new byte[] { 2 });
        }
    }

    private File levelDat() {
        return new File(world, "level.dat");
    }

    @Test
    public void snapshotFiles_WhenDeletedBeforeARetriedCopy_LaterFilesKeepTheirContents() throws Exception {
        options.snapshotMetaFiles = true;
        File retried = new File(world, "retried.dat") {

            private int copies;

            @Override
            public Path toPath() {
                // Deleted after its first copy was rejected, just before the retry opens it
                for (StackTraceElement frame : new Throwable().getStackTrace()) {
                    if (frame.getMethodName().equals("copySnapshotFile") && ++copies == 2) FileUtils.delete(this);
                    if (frame.getMethodName().equals("copySnapshotFile")) break;
                }
                return super.toPath();
            }
        };
        Files.write(retried.toPath(), new byte[100_000]);
        File later = new File(world, "data/later.dat");
        FileUtils.ensureExists(later.getParentFile());
        Files.write(later.toPath(), new byte[] { 5, 6, 7 });

        BackupCandidates candidates = mockCandidates(retried, later, levelDat());
        WorldFile first = candidates.getFiles().get(0);
        first.listedModified = Files.getLastModifiedTime(retried.toPath()).toMillis() - 10_000;

        BackupResult.Save result = new BackupRoutine(universe, options, CommonsCompressor::new).save();

        assertNull(result.error);
        assertEquals(Collections.singletonList(FileUtils.getRelativePath(retried)), result.deletedFiles);
        try (ZipFile zip = new ZipFile(result.destination)) {
            assertNull(zip.getEntry(FileUtils.getRelativePath(retried)));
            assertArchived(zip, "later", "data/later.dat", new byte[] { 5, 6, 7 });
        }
    }

    @Test
    public void archive_FilesDeletedDuringBackup_AreLeftOutAndReported() throws Exception {
        options.snapshotMetaFiles = true;
        options.world = world;
        // Read live, read live from live_backup_files, and copied on demand by the player guard
        String[] deleted = { "data/villages.dat", "opencomputers/drive/init.lua",
                "playerdata/" + UUID.randomUUID() + ".dat" };
        String[] kept = { "data/Forestry.dat", "opencomputers/drive/other.lua", "playerdata/other.dat" };
        for (String name : deleted) writeNamed(name);
        for (String name : kept) writeNamed(name);

        int previousLevel = ServerUtilitiesConfig.backups.compression_level;
        try {
            for (boolean legacy : new boolean[] { false, true }) {
                for (int level : new int[] { 0, 1 }) {
                    String label = (legacy ? "legacy" : "commons") + " level " + level;
                    ServerUtilitiesConfig.backups.compression_level = level;
                    for (String name : deleted) writeNamed(name);

                    ICompress spy = spy(legacy ? new LegacyCompressor() : new CommonsCompressor());
                    doAnswer(call -> {
                        for (String name : deleted) Files.delete(new File(world, name).toPath());
                        return call.callRealMethod();
                    }).when(spy).createOutputStream(any());

                    BackupResult.Save result = new BackupRoutine(universe, options, () -> spy).save();
                    assertNull(label, result.error);
                    List<String> expected = new ArrayList<>();
                    for (String name : deleted) expected.add(FileUtils.getRelativePath(new File(world, name)));
                    assertEquals(label, sorted(expected), sorted(result.deletedFiles));

                    try (ZipFile zip = new ZipFile(result.destination)) {
                        for (String name : deleted) {
                            assertNull(
                                    label + ": " + name,
                                    zip.getEntry(FileUtils.getRelativePath(new File(world, name))));
                        }
                        for (String name : kept)
                            assertArchived(zip, label, name, name.getBytes(StandardCharsets.UTF_8));
                    }
                }
            }
        } finally {
            ServerUtilitiesConfig.backups.compression_level = previousLevel;
        }
    }

    @Test
    public void archive_FileMissingForAMoment_IsReadAgain() throws Exception {
        options.snapshotMetaFiles = true;
        options.world = world;
        // Read live, read live from live_backup_files, and copied on demand by the player guard
        String[] replaced = { "data/villages.dat", "opencomputers/drive/init.lua",
                "playerdata/" + UUID.randomUUID() + ".dat" };
        for (String name : replaced) writeNamed(name);
        Set<String> missingOnce = new HashSet<>();
        for (String name : replaced) missingOnce.add(FileUtils.getRelativePath(new File(world, name)));

        ICompress spy = spy(new CommonsCompressor());
        // As if each was caught between the delete and the rename of a replacement
        doAnswer(call -> {
            if (missingOnce.remove(call.<String>getArgument(1))) throw new NoSuchFileException("replacing");
            return call.callRealMethod();
        }).when(spy).addFileToArchive(any(), any());
        doAnswer(call -> {
            if (missingOnce.remove(call.<ZipEntry>getArgument(1).getName())) throw new NoSuchFileException("replacing");
            return call.callRealMethod();
        }).when(spy).addStreamToArchive(any(), any());

        BackupResult.Save result = new BackupRoutine(universe, options, () -> spy).save();

        assertNull(result.error);
        assertEquals(Collections.emptyList(), result.deletedFiles);
        assertEquals(Collections.emptySet(), missingOnce);
        try (ZipFile zip = new ZipFile(result.destination)) {
            for (String name : replaced) assertArchived(zip, name, name, name.getBytes(StandardCharsets.UTF_8));
        }
    }

    @Test
    public void snapshotFiles_FileMissingForAMoment_IsCopiedAgain() throws Exception {
        options.snapshotMetaFiles = true;
        File replaced = new File(world, "level.dat") {

            private boolean missed;

            @Override
            public Path toPath() {
                // The first copy opens it between the delete and the rename of a replacement
                for (StackTraceElement frame : new Throwable().getStackTrace()) {
                    if (frame.getMethodName().equals("copySnapshotFile") && !missed) {
                        missed = true;
                        return super.toPath().resolveSibling("level.dat.replacing");
                    }
                }
                return super.toPath();
            }
        };
        Files.write(replaced.toPath(), new byte[] { 1, 2, 3 });

        mockCandidates(replaced);
        BackupResult.Save result = new BackupRoutine(universe, options, CommonsCompressor::new).save();

        assertNull(result.error);
        assertEquals(Collections.emptyList(), result.deletedFiles);
        try (ZipFile zip = new ZipFile(result.destination)) {
            assertArchived(zip, "replaced", "level.dat", new byte[] { 1, 2, 3 });
        }
    }

    @Test
    public void claimOnly_RegionDeletedDuringBackup_IsReportedAndNotRecreated() throws Exception {
        options.writeOnlyClaimedChunks = true;
        options.onlyClaimed = true;
        WorldFile region = WorldFile.from(BackupCandidates.OVERWORLD, world, "region/r.0.0.mca");
        writeToRegion(region, 0, 0, "claimed");
        claim(new ChunkDimPos(0, 0, 0));

        ICompress spy = spy(new CommonsCompressor());
        doAnswer(call -> {
            Files.delete(region.backing().toPath());
            return call.callRealMethod();
        }).when(spy).createOutputStream(any());

        BackupResult.Save result = new BackupRoutine(universe, options, () -> spy).save();

        assertNull(result.error);
        assertEquals(Collections.singletonList(region.runtimeRelativePath()), result.deletedFiles);
        assertFalse("trimming must not create it again", region.backing().exists());
        try (ZipFile zip = new ZipFile(result.destination)) {
            assertNull(zip.getEntry(region.runtimeRelativePath()));
        }
    }

    @Test
    public void snapshotFiles_WhenStableModDataIsLinked_SnapshotsIt() throws Exception {
        options.snapshotMetaFiles = true;
        options.world = world;

        // AE2/spawndata is normally read live, but only when it is the world's own folder
        File outside = FileUtils.ensureExists(new File(build, "outside"));
        Files.write(new File(outside, "keep.dat").toPath(), new byte[] { 42 });
        File spawndata = new File(FileUtils.ensureExists(new File(world, "AE2")), "spawndata");
        try {
            Files.createSymbolicLink(spawndata.toPath(), outside.toPath().toAbsolutePath());
        } catch (IOException | UnsupportedOperationException | SecurityException unsupported) {
            Assume.assumeNoException(unsupported);
        }

        verifyInSnapshot(() -> Collections.singletonList(new File(spawndata, "keep.dat")));
        BackupResult.Save result = routine.save();

        assertNull(result.error);
        verify(compressor, times(2)).close();
    }

    @Test
    public void snapshotFiles_WhenStableModDataIsFileLinkInsideWorld_SnapshotsIt() throws Exception {
        options.snapshotMetaFiles = true;
        options.world = world;

        // The target is the world's own file, but the save-gated name belongs to the link, not the target
        File target = new File(world, "changing.dat");
        Files.write(target.toPath(), new byte[] { 1, 2, 3 });
        File link = new File(FileUtils.ensureExists(new File(world, "data")), "villages.dat");
        try {
            Files.createSymbolicLink(link.toPath(), target.toPath().toAbsolutePath());
        } catch (IOException | UnsupportedOperationException | SecurityException unsupported) {
            Assume.assumeNoException(unsupported);
        }

        verifyInSnapshot(() -> Arrays.asList(target, link));
        BackupResult.Save result = routine.save();

        assertNull(result.error);
        verify(compressor, times(2)).close();
    }

    @Test
    public void verifyBackupName_WhenNameEscapesStorage_Throws() {
        for (String name : new String[] { "../escape", "..\\escape", new File(build, "escape").getAbsolutePath(),
                "C:escape", "invalid\u0000name" }) {
            options.customName = name;
            BackupRoutine routine = new BackupRoutine(universe, options, () -> compressor);

            assertThrows(name, IllegalArgumentException.class, routine::save);
        }

        assertFalse(new File(build, "escape.zip").exists());
        verify(universe.server.getConfigurationManager(), never()).saveAllPlayerData();
        verifyNoInteractions(compressor);
    }

    @Test
    public void verifyBackupName_WhenDestinationIsDirectory_Throws() throws IOException {
        File directory = FileUtils.ensureExists(new File(backups, "taken.zip"));
        File contents = new File(directory, "keep");
        Files.write(contents.toPath(), new byte[] { 1 });
        options.customName = "taken";

        for (boolean overwrite : new boolean[] { false, true }) {
            options.overwrite = overwrite;
            assertThrows(IllegalArgumentException.class, new BackupRoutine(universe, options)::verifyBackupName);
        }

        assertTrue(contents.isFile());
    }

    @Test
    public void save_WhenNameTakenDuringCompression_KeepsOtherFile() throws Exception {
        options.customName = "checkpoint";
        File checkpoint = new File(backups, "checkpoint.zip");
        byte[] other = { 1, 2, 3 };

        ICompress race = new LegacyCompressor() {

            @Override
            public void close() throws Exception {
                super.close();
                Files.write(checkpoint.toPath(), other);
            }
        };
        BackupResult.Save result = new BackupRoutine(universe, options, () -> race).save();

        assertTrue(result.error instanceof FileAlreadyExistsException);
        assertNull(result.destination);
        assertArrayEquals(other, Files.readAllBytes(checkpoint.toPath()));
        String[] temporaries = backups.list((dir, name) -> name.startsWith(".su-save-"));
        assertEquals(0, temporaries == null ? 0 : temporaries.length);
    }

    @Test
    public void save_ArchivePermissions_OrdinaryWhenNewAndKeptWhenOverwritten() throws IOException {
        Assume.assumeNotNull(Files.getFileAttributeView(backups.toPath(), PosixFileAttributeView.class));
        options.customName = "posix";
        File archive = new File(backups, "posix.zip");

        // a new archive gets the mode of any newly created file, not the private staging mode
        File reference = new File(build, "reference");
        Files.write(reference.toPath(), new byte[] { 1 });
        assertNull(new BackupRoutine(universe, options).save().error);
        assertEquals(
                Files.getPosixFilePermissions(reference.toPath()),
                Files.getPosixFilePermissions(archive.toPath()));

        Set<PosixFilePermission> permissions = PosixFilePermissions.fromString("rw-r-----");
        Files.setPosixFilePermissions(archive.toPath(), permissions);
        options.overwrite = true;
        assertNull(new BackupRoutine(universe, options).save().error);
        assertEquals(permissions, Files.getPosixFilePermissions(archive.toPath()));
    }

    @Test
    public void save_WhenArchiveFails_PreservesPreviousBackupAndCleansUp() throws Exception {
        options.snapshotMetaFiles = true;
        options.world = world;
        options.customName = "failure";
        options.overwrite = true;

        File archive = new File(backups, "failure.zip");
        byte[] previous = { 7, 8, 9 };

        for (boolean legacy : new boolean[] { false, true }) {
            for (String failure : new String[] { "unreadable-live", "cancel", "close" }) {
                String label = (legacy ? "legacy " : "commons ") + failure;

                // Stable mod data is read live while archiving, after the snapshot was taken
                File live = new File(world, "AE2/spawndata/0_0_0.dat");
                FileUtils.ensureExists(live.getParentFile());
                Files.write(live.toPath(), new byte[] { 42 });
                Files.write(archive.toPath(), previous);

                ICompress spy = spy(legacy ? new LegacyCompressor() : new CommonsCompressor());
                if (failure.equals("unreadable-live")) {
                    doThrow(new IOException("injected read failure")).when(spy).addFileToArchive(any(), any());
                }
                if (failure.equals("cancel")) {
                    doAnswer(call -> {
                        call.callRealMethod();
                        Thread.currentThread().interrupt();
                        return null;
                    }).when(spy).addFileToArchive(any(), any());
                }
                if (failure.equals("close")) {
                    doAnswer(call -> {
                        call.callRealMethod();
                        throw new IOException("injected close failure");
                    }).when(spy).close();
                }

                BackupResult.Save result;
                try {
                    result = new BackupRoutine(universe, options, () -> spy).save();
                } finally {
                    Thread.interrupted();
                }

                assertNotNull(label, result.error);
                assertNull(label, result.destination);
                assertArrayEquals(label, previous, Files.readAllBytes(archive.toPath()));
                assertNoTempFolders(label);
                String[] temporaries = backups.list((dir, name) -> name.startsWith(".su-save-"));
                assertEquals(label, 0, temporaries == null ? 0 : temporaries.length);
            }
        }
    }

    @Test
    public void save_TempFiles_KeptInOwnFolderAndOtherRunsLeftAlone() throws Exception {
        options.snapshotMetaFiles = true;
        options.onlyClaimed = true;
        options.writeOnlyClaimedChunks = true;

        WorldFile region = worldFile(BackupCandidates.OVERWORLD, "region/r.0.0.mca");
        writeToRegion(region, 0, 0, "claimed");
        claim(new ChunkDimPos(0, 0, 0));
        writeNamed("playerdata/player.dat");

        // Stands in for a backup abandoned by a timed out stop, which may still be reading its files
        File abandoned = new File(BackupRoutine.BACKUP_TEMP_FOLDER, "backup-abandoned/snapshot/level.dat");
        FileUtils.ensureExists(abandoned.getParentFile());
        Files.write(abandoned.toPath(), new byte[] { 1 });

        Path tempRoot = BackupRoutine.BACKUP_TEMP_FOLDER.toPath().toAbsolutePath().normalize();
        List<Path> fromTemp = new ArrayList<>();
        ICompress spy = spy(new CommonsCompressor());
        doAnswer(call -> {
            Path file = call.<File>getArgument(0).toPath().toAbsolutePath().normalize();
            if (file.startsWith(tempRoot)) fromTemp.add(tempRoot.relativize(file));
            return call.callRealMethod();
        }).when(spy).addFileToArchive(any(), any());

        try {
            BackupResult.Save result = new BackupRoutine(universe, options, () -> spy).save();
            assertNull(result.error);

            // The trimmed region comes from this run's own folder; player data is streamed from its spool
            assertEquals(fromTemp.toString(), 1, fromTemp.size());
            Path run = fromTemp.get(0).getName(0);
            assertNotEquals(Paths.get("backup-abandoned"), run);
            verify(spy).addStreamToArchive(
                    any(),
                    argThat(
                            entry -> entry.getName()
                                    .equals(FileUtils.getRelativePath(new File(world, "playerdata/player.dat")))));

            assertFalse(tempRoot.resolve(run).toFile().exists());
            assertTrue(abandoned.isFile());
        } finally {
            BackupRoutine.deleteAbandonedTempFolders();
        }
    }

    @Test
    public void deleteAbandonedTempFolders_RemovesLeftoverRuns() throws IOException {
        File leftover = new File(BackupRoutine.BACKUP_TEMP_FOLDER, "backup-crashed/claimed-1.mca");
        FileUtils.ensureExists(leftover.getParentFile());
        Files.write(leftover.toPath(), new byte[] { 1 });

        BackupRoutine.deleteAbandonedTempFolders();

        assertNoTempFolders(null);
    }

    @Test
    public void additionalFiles_SkipsBackupMetadataFile() throws IOException {
        // With no exclusions configured, removeMatching returns early, so only addAdditionalFiles can drop it
        assertTrue(options.excludedBackupFiles.isEmpty());

        File extra = FileUtils.ensureExists(new File(build, "extra"));
        File kept = new File(extra, "keep.txt");
        File stray = new File(extra, ICompress.BACKUP_METADATA_ENTRY);
        Files.write(kept.toPath(), new byte[] { 1 });
        Files.write(stray.toPath(), BackupFixtures.metadata("other-world", 0, null));
        options.additionalBackupFiles = Collections.singletonList(FileUtils.getRelativePath(extra));

        BackupResult.Save result = new BackupRoutine(universe, options).save();
        assertNull(result.error);

        try (ZipFile zip = new ZipFile(result.destination)) {
            assertNotNull(zip.getEntry(FileUtils.getRelativePath(kept)));
            assertNull(zip.getEntry(FileUtils.getRelativePath(stray)));
            assertNotNull(zip.getEntry(ICompress.BACKUP_METADATA_ENTRY));
        }
    }

    @Test
    public void snapshotFiles_StableModDataReadLiveAndOtherModDataFromSnapshot() throws Exception {
        options.snapshotMetaFiles = true;
        options.world = world;
        // Covers how zone maps are read when backups include them
        options.excludeZoneMaps = false;

        // Save-gated files, and everything in the folders the worker lists
        String[] stable = { "level.dat", "level.dat_old", "forcedchunks.dat", "multipart.dat", "pocketplane.dat",
                "labyrinth.dat", "labyrinth.dat_old", "labyrinth_v2.dat", "labyrinth_v2.dat_old", "data/villages.dat",
                "data/Forestry.dat", "RedstoneEther/node1.dat", "RedstoneEther/dimMap.dat", "cofh/EnderFrequencies.cfg",
                "cofh/EnderDestinations.cfg", "DIM7/level.dat", "DIM7/forcedchunks.dat", "DIM7/multipart.dat",
                "DIM7/data/villages.dat", "DIM7/RedstoneEther/fmap.dat", "DIM7/region/r.0.0.mca_backup",
                "AE2/spawndata/0_0_0.dat", "AE2/spawndata/nested/unrecognized.dat", "betterquesting/QuestDatabase.json",
                "betterquesting/QuestProgress/player.json",
                "betterquesting/backup/3.8.75-GTNH/QuestDatabase_backup_3.8.75-GTNH.json", "gtnhteams/team.json",
                "EnderStorage/data1.dat", "backpacks/backpacks/backpack.dat", "gregtech/Pollution.0.0.dat",
                "DIM7/gregtech/UO.0.0.dat", "DIM7/DIM7/gregtech/Pollution.0.0.dat", "buildcraft/zonemap/world/r0,0.nbt",
                "buildcraft/zonemap/r0,0.nbt", "tempora/databases/blocks.db", "data/DistantHorizons.sqlite",
                "DIM7/data/DistantHorizons.sqlite-shm", "opencomputers/drive/file.lua", "opencomputers/state/m.dat" };
        // Includes near misses of the save-gated patterns, which must still be snapshotted
        String[] live = { "AE2/compass/0_0_0.dat", "AE2/settings.cfg", "QuestLoot.json",
                "AE2/spawndata-extra/0_0_0.dat", "data/notes.txt", "data/nested/villages.dat", "data/idcounts.dat",
                "data/TG-SaveData.dat", "DIM7/data/idcounts.dat", "RedstoneEther/fprop.dat", "AE2/forcedchunks.dat",
                "AE2/level.dat", "DIM7/extra/multipart.dat", "DIM7/DIM7/forcedchunks.dat", "DIM7/pocketplane.dat",
                "cofh/other.cfg", "DIM7/cofh/EnderFrequencies.cfg", "DIM7/betterquesting/QuestDatabase.json",
                "DIM7/tempora/blocks.db", "extra/gregtech/Pollution.0.0.dat", "DIM7/opencomputers/drive/file.lua",
                "DIM7/playerdata/player.dat", "playerdata/nested/player.dat", "DIM7/labyrinth.dat", "labyrinth_vx.dat",
                "labyrinth.dat.bak" };

        int previousLevel = ServerUtilitiesConfig.backups.compression_level;
        try {
            for (boolean legacy : new boolean[] { false, true }) {
                for (boolean claimed : new boolean[] { false, true }) {
                    for (int level : new int[] { 0, 1 }) {
                        String label = (legacy ? "legacy" : "commons") + (claimed ? " claimed" : " whole")
                                + " level "
                                + level;
                        ServerUtilitiesConfig.backups.compression_level = level;
                        options.onlyClaimed = claimed;
                        if (claimed) claim();

                        for (String name : stable) writeNamed(name);
                        for (String name : live) writeNamed(name);

                        // Archiving starts after the snapshot: stable files are read live and pick up this write,
                        // everything else must come from the snapshot and keep its original contents
                        ICompress spy = spy(legacy ? new LegacyCompressor() : new CommonsCompressor());
                        doAnswer(call -> {
                            for (String name : stable) Files.write(new File(world, name).toPath(), new byte[] { 99 });
                            for (String name : live) Files.write(new File(world, name).toPath(), new byte[] { 99 });
                            return call.callRealMethod();
                        }).when(spy).createOutputStream(any());

                        BackupResult.Save result = new BackupRoutine(universe, options, () -> spy).save();
                        assertNull(label, result.error);

                        try (ZipFile zip = new ZipFile(result.destination)) {
                            for (String name : stable) assertArchived(zip, label, name, new byte[] { 99 });
                            for (String name : live)
                                assertArchived(zip, label, name, name.getBytes(StandardCharsets.UTF_8));
                        }
                    }
                }
            }
        } finally {
            ServerUtilitiesConfig.backups.compression_level = previousLevel;
        }
    }

    @Test
    public void playerFiles_SavedDuringBackup_KeepTheirContentsFromBefore() throws Exception {
        options.snapshotMetaFiles = true;
        options.world = world;
        UUID id = UUID.randomUUID();
        String[] saved = { "playerdata/" + id + ".dat", "playerdata/Steve.baub", "playerdata/steve.thaum",
                "stats/" + id + ".json", "NEI/players/Steve.dat", "logisticspipes/" + id + ".info",
                "logisticspipes/names/Steve.info" };
        String unhooked = "playerdata/" + UUID.randomUUID() + ".dat";
        for (String name : saved) writeNamed(name);
        writeNamed(unhooked);

        ICompress spy = spy(new CommonsCompressor());
        doAnswer(call -> {
            Thread.sleep(10);
            PlayerFileGuard.onPlayerSave(id, "Steve");
            for (String name : saved) Files.write(new File(world, name).toPath(), new byte[] { 99 });
            // Not copied up front, so a write no hook saw is read as the worker finds it
            Files.write(new File(world, unhooked).toPath(), new byte[] { 99 });
            return call.callRealMethod();
        }).when(spy).createOutputStream(any());

        BackupResult.Save result = new BackupRoutine(universe, options, () -> spy).save();
        assertNull(result.error);
        try (ZipFile zip = new ZipFile(result.destination)) {
            for (String name : saved) assertArchived(zip, "saved", name, name.getBytes(StandardCharsets.UTF_8));
            assertArchived(zip, "unhooked", unhooked, new byte[] { 99 });
        }
        assertEquals(entries(new String[] { unhooked }), result.changedFiles);
        assertEquals(saved.length, result.playerFilesCopiedBeforeWrite);
        assertEquals(Collections.emptyList(), result.writtenFiles);

        // The hooks do nothing once the backup has ended
        PlayerFileGuard.onPlayerSave(id, "Steve");
    }

    @Test
    public void snapshotFiles_FilesReadLiveThatChange_AreReported() throws Exception {
        options.snapshotMetaFiles = true;
        options.world = world;
        // Covers how zone maps are read when backups include them
        options.excludeZoneMaps = false;
        // Player files are copied before every write the hooks see, so this one was written without them
        String[] reported = { "level.dat", "data/villages.dat", "betterquesting/QuestDatabase.json",
                "playerdata/player.dat" };
        String[] quiet = { "buildcraft/zonemap/world/r0,0.nbt", "DIM7/region/r.0.0.mca",
                "opencomputers/state/0/1.2/screen_buffer" };
        String tempora = "tempora/databases/blocks.db";
        String[] live = { "DIM7/data/DistantHorizons.sqlite-wal", "opencomputers/drive/init.lua" };
        for (String name : reported) writeNamed(name);
        for (String name : quiet) writeNamed(name);
        for (String name : live) writeNamed(name);
        writeNamed(tempora);

        for (boolean excludeTempora : new boolean[] { false, true }) {
            options.excludedBackupFiles = excludeTempora
                    ? Collections
                            .singletonList(FileUtils.getRelativePath(world.getParentFile()) + "/$WORLDNAME/tempora/**")
                    : Collections.emptyList();
            ICompress spy = spy(new CommonsCompressor());
            doAnswer(call -> {
                Thread.sleep(10);
                for (String name : reported) Files.write(new File(world, name).toPath(), new byte[] { 99 });
                for (String name : quiet) Files.write(new File(world, name).toPath(), new byte[] { 99 });
                for (String name : live) Files.write(new File(world, name).toPath(), new byte[] { 99 });
                Files.write(new File(world, tempora).toPath(), new byte[] { 99 });
                return call.callRealMethod();
            }).when(spy).createOutputStream(any());

            BackupResult.Save result = new BackupRoutine(universe, options, () -> spy).save();
            assertNull(result.error);
            assertEquals(entries(reported), sorted(result.changedFiles));
            List<String> expectedLive = new ArrayList<>(Arrays.asList(live));
            if (!excludeTempora) expectedLive.add(tempora);
            assertEquals(entries(expectedLive.toArray(new String[0])), sorted(result.liveFilesChanged));
        }

        // Nothing written during the backup
        options.excludedBackupFiles = Collections.emptyList();
        BackupResult.Save result = new BackupRoutine(universe, options, CommonsCompressor::new).save();
        assertNull(result.error);
        assertEquals(Collections.emptyList(), result.changedFiles);
        assertEquals(Collections.emptyList(), result.liveFilesChanged);
        assertFalse(
                "The file that reads the storage's clock is removed",
                Arrays.stream(world.list()).anyMatch(name -> name.startsWith(".serverutilities-clock-")));
    }

    @Test
    public void upFrontCopies_WrittenDuringBackup_AreListedButNotReported() throws Exception {
        options.snapshotMetaFiles = true;
        options.world = world;
        String[] written = { "data/idcounts.dat", "AE2/compass/0_0_0.dat", "AE2/settings.cfg" };
        String deleted = "QuestLoot.json";
        String untouched = "DIM7/data/idcounts.dat";
        for (String name : written) writeNamed(name);
        writeNamed(deleted);
        writeNamed(untouched);

        ICompress spy = spy(new CommonsCompressor());
        doAnswer(call -> {
            Thread.sleep(10);
            for (String name : written) Files.write(new File(world, name).toPath(), new byte[] { 99 });
            Files.delete(new File(world, deleted).toPath());
            return call.callRealMethod();
        }).when(spy).createOutputStream(any());

        BackupResult.Save result = new BackupRoutine(universe, options, () -> spy).save();
        assertNull(result.error);
        List<String> expected = new ArrayList<>(Arrays.asList(written));
        expected.add(deleted);
        assertEquals(entries(expected.toArray(new String[0])), sorted(result.writtenFiles));
        assertEquals(Collections.emptyList(), result.changedFiles);
        assertEquals(Collections.emptyList(), result.deletedFiles);
        try (ZipFile zip = new ZipFile(result.destination)) {
            for (String name : written) assertArchived(zip, "written", name, name.getBytes(StandardCharsets.UTF_8));
            assertArchived(zip, "deleted", deleted, deleted.getBytes(StandardCharsets.UTF_8));
        }
    }

    @Test
    public void zoneMaps_LeftOutUnlessIncluded() throws Exception {
        options.snapshotMetaFiles = true;
        options.world = world;
        String[] zoneMaps = { "buildcraft/zonemap/world/r0,0.nbt", "buildcraft/zonemap/DIM-1/r0,0.nbt" };
        String[] kept = { "buildcraft/other/r0,0.nbt", "DIM7/buildcraft/zonemap/world/r0,0.nbt" };
        for (String name : zoneMaps) writeNamed(name);
        for (String name : kept) writeNamed(name);

        for (boolean deferred : new boolean[] { false, true }) {
            for (boolean exclude : new boolean[] { false, true }) {
                String label = (deferred ? "deferred" : "listed") + (exclude ? ", excluded" : ", included");
                options.useSeparateThread = deferred;
                options.excludeZoneMaps = exclude;
                BackupResult.Save result = new BackupRoutine(universe, options, CommonsCompressor::new).save();
                assertNull(label, result.error);
                try (ZipFile zip = new ZipFile(result.destination)) {
                    for (String name : kept) assertArchived(zip, label, name, name.getBytes(StandardCharsets.UTF_8));
                    for (String name : zoneMaps) {
                        String entry = FileUtils.getRelativePath(new File(world, name));
                        if (exclude) assertNull(label, zip.getEntry(entry));
                        else assertArchived(zip, label, name, name.getBytes(StandardCharsets.UTF_8));
                    }
                }
            }
        }
    }

    @Test
    public void nameFolders_NamesFoldersLargestFirstAndLoneFilesByName() {
        assertEquals(
                "w/b/ (3 files), w/a/ (2 files), w/c.dat, w/d/e.dat",
                BackupRoutine.nameFolders(
                        Arrays.asList("w/a/1", "w/d/e.dat", "w/b/1", "w/a/2", "w/b/2", "w/c.dat", "w/b/3")));
        List<String> many = new ArrayList<>();
        for (int i = 0; i < 12; i++) many.add("w/f" + i + "/a.dat");
        many.add("w/x/1");
        many.add("w/x/2");
        String named = BackupRoutine.nameFolders(many);
        assertTrue(named, named.startsWith("w/x/ (2 files), w/f0/a.dat, "));
        assertTrue(named, named.endsWith(", ..."));
    }

    private List<String> entries(String[] names) {
        List<String> entries = new ArrayList<>();
        for (String name : names) entries.add(FileUtils.getRelativePath(new File(world, name)));
        return sorted(entries);
    }

    private static List<String> sorted(List<String> list) {
        List<String> sorted = new ArrayList<>(list);
        Collections.sort(sorted);
        return sorted;
    }

    @Test(timeout = 60_000)
    public void save_LeavesTheSavesQueuedWritesToTheWorker() throws Exception {
        options.snapshotMetaFiles = true;
        options.useSeparateThread = true;
        options.world = world;
        writeNamed("data/villages.dat");
        writeNamed("labyrinth.dat");
        // Left behind by a save that never finished
        writeNamed("data/.villages.dat-1.tmp");

        // Stands in for the writes a save queued, still pending when the server thread is done
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ThreadedFileIOBase.threadedIOInstance.queueIO(() -> {
            writing.countDown();
            try {
                if (!release.await(20, TimeUnit.SECONDS)) return false;
                Files.write(new File(world, "data/villages.dat").toPath(), new byte[] { 2 });
                Files.write(new File(world, "labyrinth.dat").toPath(), new byte[] { 3 });
                Files.write(new File(world, "data/created.dat").toPath(), new byte[] { 4 });
            } catch (InterruptedException | IOException e) {
                throw new AssertionError(e);
            }
            return false;
        });
        assertTrue(writing.await(10, TimeUnit.SECONDS));

        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            CompletableFuture<BackupResult.Save> saving;
            try {
                saving = new BackupRoutine(universe, options).save(worker);
                assertFalse("The worker waits for the queued writes", saving.isDone());
            } finally {
                release.countDown();
            }
            BackupResult.Save result = saving.get(30, TimeUnit.SECONDS);
            assertNull(result.error);

            try (ZipFile zip = new ZipFile(result.destination)) {
                assertArchived(zip, "rewritten", "data/villages.dat", new byte[] { 2 });
                assertArchived(zip, "rewritten", "labyrinth.dat", new byte[] { 3 });
                assertArchived(zip, "created", "data/created.dat", new byte[] { 4 });
                assertNull(zip.getEntry(FileUtils.getRelativePath(new File(world, "data/.villages.dat-1.tmp"))));
            }
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    public void snapshotFiles_RanksAndPlayersComeFromSnapshot() throws Exception {
        options.snapshotMetaFiles = true;
        options.useSeparateThread = true;
        options.world = world;

        File folder = new File(ServerUtilities.SERVER_FOLDER);
        File[] files = { new File(folder, "ranks.txt"), new File(folder, "players.txt") };
        for (File file : files) Assume.assumeFalse(file.exists());
        boolean createdFolder = !folder.exists();
        FileUtils.ensureExists(folder);
        try {
            for (File file : files) Files.write(file.toPath(), new byte[] { 1 });

            ICompress spy = spy(new CommonsCompressor());
            doAnswer(call -> {
                for (File file : files) Files.write(file.toPath(), new byte[] { 99 });
                return call.callRealMethod();
            }).when(spy).createOutputStream(any());

            BackupResult.Save result = new BackupRoutine(universe, options, () -> spy).save();
            assertNull(result.error);

            try (ZipFile zip = new ZipFile(result.destination)) {
                for (File file : files) {
                    ZipEntry entry = zip.getEntry(FileUtils.getRelativePath(file));
                    assertNotNull(file.getName(), entry);
                    try (InputStream in = zip.getInputStream(entry)) {
                        assertArrayEquals(file.getName(), new byte[] { 1 }, IOUtils.toByteArray(in));
                    }
                }
            }
        } finally {
            for (File file : files) Files.deleteIfExists(file.toPath());
            if (createdFolder) folder.delete();
        }
    }

    private void assertArchived(ZipFile zip, String label, String name, byte[] expected) throws IOException {
        ZipEntry entry = zip.getEntry(FileUtils.getRelativePath(new File(world, name)));
        assertNotNull(label + ": " + name, entry);
        try (InputStream in = zip.getInputStream(entry)) {
            assertArrayEquals(label + ": " + name, expected, IOUtils.toByteArray(in));
        }
    }

    private static File[] tempFolders() {
        File[] folders = BackupRoutine.BACKUP_TEMP_FOLDER.listFiles();
        return folders == null ? new File[0] : folders;
    }

    private static void assertNoTempFolders(String label) {
        assertEquals(label, Collections.emptyList(), Arrays.asList(tempFolders()));
    }

    private void writeNamed(String name) throws IOException {
        File file = new File(world, name);
        FileUtils.ensureExists(file.getParentFile());
        Files.write(file.toPath(), name.getBytes(StandardCharsets.UTF_8));
    }

    @Test // to be honest, I don't fully understand this test
    public void snapshotFiles_WhenAppendWriterOpen_CapturesCurrentContents() throws IOException {
        options.snapshotMetaFiles = true;
        routine = new BackupRoutine(universe, options);

        File payload = new File(world, "mod-data.dat");
        byte[] expected = new byte[4097];
        new Random(23).nextBytes(expected);
        Files.write(payload.toPath(), new byte[] { expected[0] });
        mockCandidates(payload, levelDat());

        // NTFS can still report the original one-byte size until this writer closes
        BackupResult.Save result;
        try (FileOutputStream writer = new FileOutputStream(payload, true)) {
            writer.write(expected, 1, expected.length - 1);
            writer.flush();
            result = routine.save();
        }

        assertNull(result.error);
        try (ZipFile zip = new ZipFile(result.destination)) {
            ZipEntry entry = zip.getEntry(FileUtils.getRelativePath(payload));
            assertNotNull(entry);
            try (InputStream in = zip.getInputStream(entry)) {
                assertArrayEquals(expected, IOUtils.toByteArray(in));
            }
        }
    }

    // compressor is our hook for testing the routine before it closes and clears, it's a bit gross but oh well
    private void verifyInSnapshot(Supplier<List<File>> files) {
        try {
            doAnswer(i -> {
                File[] runs = tempFolders();
                assertEquals(1, runs.length);
                assertTrue(new File(runs[0], "snapshot/world-data.bin").isFile());

                // Snapshotted files reach the archive from the spool, never from the live file
                for (File f : files.get()) {
                    String name = FileUtils.getRelativePath(f);
                    verify(compressor).addStreamToArchive(any(), argThat(entry -> entry.getName().equals(name)));
                    verify(compressor, times(0)).addFileToArchive(any(), eq(name));
                }
                return null;
            }).when(compressor).close();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** Pauses the IO thread the first time it finds this loader idle, so the test can queue work **/
    private static class StallingLoader extends AnvilChunkLoader {

        final CountDownLatch idle = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        private boolean paused;

        StallingLoader(File root) {
            super(root);
        }

        void enqueue(int chunkX) {
            NBTTagCompound tag = new NBTTagCompound();
            tag.setInteger("value", chunkX);
            addChunkToPending(new ChunkCoordIntPair(chunkX, 0), tag);
        }

        @Override
        public boolean writeNextIO() {
            boolean more = super.writeNextIO();
            if (!more && !paused) {
                paused = true;
                idle.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("Producer timed out");
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            }
            return more;
        }
    }

    private static class CompatibleSaver {

        public static final CompatibleSaver INSTANCE = new CompatibleSaver();
        Exception failure;

        public void flush() throws Exception {
            if (failure != null) throw failure;
        }
    }

    private WorldRegion uncompressRegion(ZipFile zip, ZipEntry entry, String dimension) throws IOException {
        File temp = FileUtils.ensureExists(new File(build, "temp"));
        File dest = Files.createTempFile(temp.toPath(), "claimed-region-", ".mca").toFile();

        try (InputStream in = zip.getInputStream(entry)) {
            Files.copy(in, dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        return new WorldRegion(dest, dimension);
    }

    private WorldFile worldFile(String dimension, String path) {
        File root = BackupCandidates.OVERWORLD.equals(dimension) ? world : new File(world, dimension);
        return WorldFile.from(dimension, root, path);
    }

    private WorldFile palettizedFile(String name) {
        return worldFile(BackupCandidates.OVERWORLD, "region/" + name + ".palettized");
    }

    private String readValue(ZipFile zip, WorldFile file, int chunkX, int chunkZ) throws IOException {
        ZipEntry entry = zip.getEntry(file.runtimeRelativePath());
        assertNotNull(entry);
        String[] value = new String[1];
        try (WorldRegion region = uncompressRegion(zip, entry, file.dimension)) {
            region.read(chunkX, chunkZ, tag -> value[0] = tag.getString("value"));
        }
        return value[0];
    }

    private static void assertArchivedUnchanged(ZipFile zip, WorldFile file) throws IOException {
        ZipEntry entry = zip.getEntry(file.runtimeRelativePath());
        assertNotNull(file.runtimeRelativePath() + " missing from archive", entry);
        try (InputStream in = zip.getInputStream(entry)) {
            assertArrayEquals(Files.readAllBytes(file.backing().toPath()), IOUtils.toByteArray(in));
        }
    }

    private void writeToRegion(WorldFile file, int chunkX, int chunkY, String value) throws IOException {
        FileUtils.ensureExists(file.backing().getParentFile());

        try (WorldRegion region = new WorldRegion(file)) {
            region.write(chunkX, chunkY, () -> {
                NBTTagCompound tag = new NBTTagCompound();
                tag.setString("value", value);
                return tag;
            });
        }
    }
}
