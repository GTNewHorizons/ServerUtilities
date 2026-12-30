package serverutils.task.backup;

import static serverutils.ServerUtilities.LOGGER;
import static serverutils.ServerUtilitiesConfig.backups;
import static serverutils.ServerUtilitiesConfig.debugging;
import static serverutils.ServerUtilitiesNotifications.BACKUP;

import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.channels.Channels;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.function.IntFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.zip.CRC32;
import java.util.zip.CheckedInputStream;
import java.util.zip.ZipEntry;

import javax.annotation.Nullable;

import net.minecraft.util.ChatComponentText;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.world.ChunkCoordIntPair;
import net.minecraft.world.MinecraftException;
import net.minecraft.world.WorldServer;
import net.minecraft.world.storage.ISaveHandler;
import net.minecraft.world.storage.ThreadedFileIOBase;
import net.minecraftforge.common.DimensionManager;

import org.apache.commons.io.output.CountingOutputStream;
import org.apache.logging.log4j.Level;
import org.jetbrains.annotations.NotNull;

import com.armisael.palettized.api.PalettizedChunks;

import lombok.Builder;
import lombok.Getter;
import serverutils.ServerUtilities;
import serverutils.data.ClaimedChunks;
import serverutils.lib.OtherMods;
import serverutils.lib.data.Universe;
import serverutils.lib.math.ChunkDimPos;
import serverutils.lib.util.CancellationToken;
import serverutils.lib.util.FileUtils;
import serverutils.lib.util.ServerUtils;
import serverutils.lib.util.StringUtils;
import serverutils.lib.util.WorldRegion;
import serverutils.lib.util.compression.ICompress;

// clear separation of concern - routine is the routine (all the logic) for actually saving the world
// do not conflate logic
public class BackupRoutine {

    private static final String DATE_PATTERN = "yyyy-MM-dd-HH-mm-ss";
    /** How many changed files the end-of-backup warning names. */
    private static final int CHANGED_FILES_NAMED = 10;
    private static final int NOT_ARCHIVED = -1;
    private static final int UNTRIMMABLE = -1;
    /** BuildCraft's zone maps, below the world folder: a picture of the world it redraws as chunks load. */
    private static final String ZONE_MAPS = "buildcraft/zonemap";
    /** How long to wait for a missing file to come back, as when a mod replaces it with a delete and a rename. */
    private static final long REPLACE_WAIT_MILLIS = 10;

    private static volatile Instant lastSuccessfulBackup = Instant.MIN;

    // Use a lock + owner to perform thread-safe tracking of who can restore world saving once it's been suspended
    private static final Object WORLD_SAVING_LOCK = new Object();
    private static final IdentityHashMap<WorldServer, Boolean> worldSaveStates = new IdentityHashMap<>();
    private static Object worldSavingOwner;
    /** Set once the suspending save is done, until saving resumes. Nothing may save world data in between. */
    private static volatile boolean savingFrozen;
    /** Dimensions whose unload waits for saving to resume, since unloading saves the world first. */
    private static final Set<Integer> deferredUnloads = new LinkedHashSet<>();
    /** Whether the running backup logs where the writes it holds back come from. */
    private static volatile boolean logWrites;
    /** The stacks of the held saves already logged during this backup. */
    private static final Set<String> loggedHolds = ConcurrentHashMap.newKeySet();

    private final Map<String, Duration> timings = new LinkedHashMap<>();
    private final Map<String, String> timingDetails = new HashMap<>();
    private final CancellationToken cancellation = new CancellationToken();
    private final Map<String, Map<String, List<ChunkDimPos>>> dimToRegionToChunkPos = new HashMap<>();
    private final Set<File> untrimmedRegions = new HashSet<>();

    /** Archive entry name -> where its bytes, captured while world saving was suspended, sit in the spool. */
    private final Map<String, SpoolEntry> snapshot = new HashMap<>();
    /**
     * One file holding every snapshotted file back to back. Creating a copy per file is far slower, above all on
     * Windows, and this runs on the server thread.
     */
    private File spool;
    private FileChannel spoolChannel;
    /** Copies player files on demand while the archive is written. */
    private PlayerFileGuard playerFiles;
    /** The archived entries that came from the up-front copy. */
    private final Map<String, WorldFile> copiedUpFront = new LinkedHashMap<>();
    private LiveFiles live = LiveFiles.NONE;
    /** Files the snapshot found deleted since they were listed. */
    private final Set<WorldFile> deletedBeforeArchive = Collections.newSetFromMap(new IdentityHashMap<>());
    /** ranks.txt and players.txt: outside the world, but snapshotted with it. */
    private final Set<File> serverFiles = new HashSet<>();
    /**
     * When world saving was suspended and every pending write had landed, by the clock of the world's storage, which
     * stamps file times. A world file read live is older.
     */
    private long frozenAt;
    /** The storage's clock minus this machine's, as on a network share whose clock is off. */
    private long storageClockOffset;
    /** Set when the autosave has just saved the players and every world it could, so this doesn't save them again. */
    private boolean afterAutosave;
    /** The worlds whose queued chunk writes the worker waits for. */
    private WorldServer[] savedWorlds = new WorldServer[0];

    static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.ofPattern(DATE_PATTERN, Locale.ROOT);

    private long timing;

    private final Universe universe;
    private final Options options;

    private String backupName;

    @Getter
    private boolean prepared;
    private Instant startedAtInstant;
    private long startedAt;
    private File temporary;
    /** This run's own folder under BACKUP_TEMP_FOLDER, so cleanup never deletes another backup's files. */
    private File tempFolder;
    private ICompress compressor;

    private Supplier<ICompress> compressorSupplier = ICompress::createCompressor;
    private BackupCandidates candidates;

    public static final File BACKUP_TEMP_FOLDER = new File("serverutilities/temp/");

    static {
        ServerUtilities.LOGGER.info("Backups folder - {}", getDefaultBackupFolder().getAbsolutePath());
    }

    public static File getDefaultBackupFolder() {
        File folder = backups.backup_folder_path.isEmpty() ? new File("/backups/")
                : new File(backups.backup_folder_path);
        if (!folder.exists()) folder.mkdirs();
        return folder;
    }

    /** Deletes temp folders left by interrupted backups. Only call while no backup can be running. */
    public static void deleteAbandonedTempFolders() {
        try {
            FileUtils.delete(BACKUP_TEMP_FOLDER);
        } catch (RuntimeException e) {
            LOGGER.warn("Could not delete abandoned temporary backup folders", e);
        }
    }

    public static boolean isWorldSavingSuspended() {
        synchronized (WORLD_SAVING_LOCK) {
            return !worldSaveStates.isEmpty();
        }
    }

    /** Whether a backup has world saving suspended and its own save is done, so world data must not be saved now. */
    public static boolean isSavingFrozen() {
        return savingFrozen;
    }

    /** Whether a save a mod calls directly must wait for the backup to end. Logs each new caller if asked to. */
    public static boolean holdDirectSave() {
        if (!savingFrozen) return false;
        if (logWrites) {
            Throwable caller = new Throwable("Held save called from");
            if (loggedHolds.add(Arrays.toString(caller.getStackTrace()))) {
                LOGGER.info("Holding back a world data save until the backup ends", caller);
            }
        }
        return true;
    }

    /** Keeps a dimension that loads during a backup from saving until the backup finishes. */
    public static void suspendLoadedWorld(WorldServer world) {
        synchronized (WORLD_SAVING_LOCK) {
            if (worldSaveStates.isEmpty()) return;
            if (worldSaveStates.putIfAbsent(world, world.levelSaving) == null) {
                LOGGER.info(
                        "Dimension {} loaded during a backup; world saving suspended there until it finishes",
                        world.provider.dimensionId);
            }
            world.levelSaving = true;
        }
    }

    static void suspendWorldSaving(Object owner, WorldServer[] worlds) throws MinecraftException {
        suspendWorldSaving(owner, worlds, false);
    }

    /**
     * Flushes every world to disk and keeps it from saving until it is resumed. Only one routine can hold the
     * suspension at a time, so this throws if another already does. Right after the autosave, only worlds with saving
     * off are saved, since the autosave skipped those. Returns how many worlds it saved.
     */
    static int suspendWorldSaving(Object owner, WorldServer[] worlds, boolean afterAutosave) throws MinecraftException {
        synchronized (WORLD_SAVING_LOCK) {
            if (!worldSaveStates.isEmpty()) {
                // Must not resume: the suspension belongs to the other backup.
                throw new IllegalStateException(
                        "World saving is already suspended, likely because another backup is running or has just completed");
            }
            worldSavingOwner = owner;
            try {
                int saved = 0;
                Set<ISaveHandler> lockChecked = Collections.newSetFromMap(new IdentityHashMap<>());
                for (WorldServer world : worlds) {
                    if (world == null) continue;
                    worldSaveStates.putIfAbsent(world, world.levelSaving);
                    if (afterAutosave && !world.levelSaving) {
                        // The autosave only logs a lost session lock, which must stop the backup
                        if (lockChecked.add(world.getSaveHandler())) world.checkSessionLock();
                    } else {
                        world.levelSaving = false;
                        world.saveAllChunks(true, null);
                        saved++;
                    }
                    world.levelSaving = true;
                }
                savingFrozen = true;
                LOGGER.info("Suspended world saving in {} dimensions for backup", worldSaveStates.size());
                return saved;
            } catch (Exception e) {
                resumeWorldSaving();
                throw e;
            }
        }
    }

    /** Resumes saving, unless the suspension is held by someone else (for example after a rejected suspend). */
    static void resumeWorldSaving(Object owner) {
        synchronized (WORLD_SAVING_LOCK) {
            if (owner == worldSavingOwner) resumeWorldSaving();
        }
    }

    /** Resumes saving whoever suspended it, for shutdown and failure paths. */
    static void resumeWorldSaving() {
        synchronized (WORLD_SAVING_LOCK) {
            if (!worldSaveStates.isEmpty()) {
                LOGGER.info(
                        "Restored previous world-saving states in {} dimensions after backup",
                        worldSaveStates.size());
            }
            try {
                worldSaveStates.forEach((world, levelSaving) -> world.levelSaving = levelSaving);
            } finally {
                // A failed restore must not leave the suspension held, or every later backup would be refused.
                worldSaveStates.clear();
                worldSavingOwner = null;
                savingFrozen = false;
                loggedHolds.clear();
            }
        }
    }

    /**
     * Called on the server thread before Forge unloads the dimensions in {@code queue}. While saving is suspended this
     * takes them out of the queue; once it resumes it puts back those still loaded and without players.
     */
    public static void deferUnloads(List<Integer> queue) {
        deferUnloads(queue, DimensionManager::getWorld);
    }

    static void deferUnloads(List<Integer> queue, IntFunction<WorldServer> worlds) {
        synchronized (WORLD_SAVING_LOCK) {
            if (!worldSaveStates.isEmpty()) {
                for (int id : queue) {
                    if (deferredUnloads.add(id)) LOGGER.info("Dimension {} will unload after the backup", id);
                }
                queue.clear();
                return;
            }
            if (deferredUnloads.isEmpty()) return;
            for (int id : deferredUnloads) {
                WorldServer world = worlds.apply(id);
                // Forge doesn't check for players when unloading, and anyone who came back meanwhile keeps it loaded
                if (world != null && world.playerEntities.isEmpty() && !queue.contains(id)) queue.add(id);
            }
            deferredUnloads.clear();
        }
    }

    /** Forgets unloads held for a server that has stopped. */
    public static void clearDeferredUnloads() {
        synchronized (WORLD_SAVING_LOCK) {
            deferredUnloads.clear();
        }
    }

    public BackupRoutine(Universe universe, Options options, Supplier<ICompress> compressorSupplier) {
        this.universe = universe;
        this.compressorSupplier = compressorSupplier;
        this.options = options;
    }

    public BackupRoutine(Universe universe, Options options) {
        this.universe = universe;
        this.options = options;
    }

    public static Instant getLastSuccessTime() {
        return lastSuccessfulBackup;
    }

    public void verifyBackupName() {
        if (backupName == null) {
            backupName = determineBackupName(options);
        }
    }

    public BackupResult.Save save() {
        try {
            return save(Runnable::run).get();
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException rte) throw rte;
            throw new RuntimeException(e.getCause());
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
    }

    public CompletableFuture<BackupResult.Save> save(Executor executor) {
        BackupResult.Save result = new BackupResult.Save(options.world, options.incremental);

        verifyBackupName();

        startedAtInstant = Instant.now();
        startedAt = System.nanoTime();
        timing = System.nanoTime();
        compressor = compressorSupplier.get();

        prepared = preroutine(result);
        if (!prepared) {
            return CompletableFuture.completedFuture(result.finished());
        }

        if (!options.useSeparateThread) {
            executor = Runnable::run;
        }

        try {
            return CompletableFuture.supplyAsync(() -> doSaveAndFinish(result), executor);
        } catch (RuntimeException | Error e) {
            cleanup();
            throw e;
        }
    }

    public void cancel() {
        cancellation.cancel();
    }

    /** Marks this backup as starting right after the autosave, on the server thread, before {@link #save}. */
    void startAfterAutosave() {
        afterAutosave = true;
    }

    boolean isAfterAutosave() {
        return afterAutosave;
    }

    /** The backup worker. Failures are recorded on the result rather than thrown, and cleanup always runs. */
    private BackupResult.Save doSaveAndFinish(BackupResult.Save result) {
        try {
            doSave(result);
        } catch (Throwable t) {
            result.error = t;
            reportFailure(t);
        } finally {
            finish();
        }
        return result.finished();
    }

    private void reportFailure(Throwable t) {
        if (isCancellation(t)) {
            LOGGER.info("Backup cancelled, deleting partial archive");
            return;
        }

        LOGGER.error("An error occurred while saving backup", t);
        try {
            ServerUtils.notifyChat(
                    universe.server,
                    null,
                    StringUtils.color("cmd.backup_fail", EnumChatFormatting.RED, t.getMessage()));
        } catch (RuntimeException e) {
            LOGGER.warn("Could not report the backup failure", e);
        }
    }

    /** Logs the timings, then cleans up even if logging fails. The timings are cleared by cleanup, so log first. */
    private void finish() {
        try {
            logTiming("archive");
        } catch (RuntimeException e) {
            LOGGER.warn("Could not log backup timing", e);
        }
        cleanup();
    }

    private boolean isCancellation(Throwable t) {
        return cancellation.isCancelled() || t instanceof InterruptedIOException
                || t instanceof ClosedByInterruptException;
    }

    private boolean preroutine(BackupResult.Save result) {
        boolean prepared = false;
        try {
            logWrites = options.logWrites;
            savedWorlds = universe.server.worldServers.clone();
            if (afterAutosave) {
                // The autosave saved the players, then every world with saving on
                int saved = suspendWorldSaving(this, universe.server.worldServers, true);
                recordTiming("world save", "after the autosave; saved " + saved + " worlds with saving off");
            } else {
                // Must run before saveAllChunks so level.dat is written with the current host inventory, otherwise
                // the single-player host's inventory in the backup is stale and items can dupe/vanish on restore.
                universe.server.getConfigurationManager().saveAllPlayerData();
                recordTiming("player save");
                suspendWorldSaving(this, universe.server.worldServers, false);
                recordTiming("world save");
            }

            if (!options.silent) {
                BACKUP.sendAll(StringUtils.color("cmd.backup_start", EnumChatFormatting.LIGHT_PURPLE));
            }

            // unique folder per backup to ensure that an abandoned backup cannot cleanup another run's files
            tempFolder = Files.createTempDirectory(FileUtils.ensureExists(BACKUP_TEMP_FOLDER).toPath(), "backup-")
                    .toFile();

            if (options.onlyClaimed) {
                if (!ClaimedChunks.isActive()) throw new IllegalStateException("Chunk claiming is not active");
                ClaimedChunks.instance.processQueue();
                Set<ChunkDimPos> claimed = ClaimedChunks.instance.getAllClaimedPositions();
                Map<Integer, String> dimensionFolders = resolveDimensionFolders();
                // Every registered dimension gets an entry even without claims, so its unclaimed regions are dropped.
                for (String folder : dimensionFolders.values()) {
                    dimToRegionToChunkPos.computeIfAbsent(folder, dim -> new HashMap<>());
                }
                claimed.forEach(pos -> {
                    String dimName = dimensionFolders
                            .getOrDefault(pos.dim, pos.dim == 0 ? BackupCandidates.OVERWORLD : null);
                    // If the dimension doesn't exist assume that the claim is from a previous dimension and it should
                    // not be considered known at this point.
                    if (dimName == null) return;
                    // pre-compute and map chunk positions to their specific regions
                    Map<String, List<ChunkDimPos>> positions = dimToRegionToChunkPos
                            .computeIfAbsent(dimName, dim -> new HashMap<>());
                    String region = "r." + (pos.posX >> 5) + "." + (pos.posZ >> 5);
                    positions.computeIfAbsent(region, r -> new ArrayList<>()).add(pos);
                });
                if (claimed.isEmpty()) {
                    LOGGER.warn("Claim-only backup has no claimed chunks; known dimension regions will be omitted");
                }
            }

            recordTiming("setup");
            universe.saveForBackup();
            recordTiming("SU data save");

            // The writes the save queued are left to the worker. The save writes none of the files copied here through
            // those queues, and the worker looks again for the files they create.
            if (options.snapshotMetaFiles && options.useSeparateThread) {
                live = new LiveFiles(options.liveBackupFiles);
                candidates = listWorld(true);
                recordTiming(
                        "file scan",
                        candidates.count() + " files, " + candidates.deferredCount() + " folders left to the worker");
                long bytes = snapshotFiles(candidates, result.deletedFiles);
                playerFiles = new PlayerFileGuard(
                        spool,
                        candidates.getFiles(PlayerFileGuard::isPlayerFile),
                        options.logWrites);
                PlayerFileGuard.activate(playerFiles);
                recordTiming(
                        "file snapshot",
                        snapshot.size() + " files, "
                                + FileUtils.getSizeString(bytes)
                                + ", "
                                + playerFiles.size()
                                + " player files left to the worker");
            }

            prepared = true;
        } catch (Exception e) {
            ServerUtils.notifyChat(
                    universe.server,
                    null,
                    new ChatComponentText(
                            EnumChatFormatting.RED + "An error occurred while preparing backup. " + e.getMessage()));
            ServerUtilities.LOGGER.info("An error occurred while preparing backup, Aborting!", e);
            result.error = e;
        } finally {
            // Logged here, so it only covers the pause before the archive is written.
            logTiming("server-thread");
            timings.clear();
            timingDetails.clear();
            if (!prepared) cleanup();
        }
        return prepared;
    }

    private void doSave(BackupResult.Save result) throws Exception {
        cancellation.enable();
        startedAt = System.nanoTime();
        timing = startedAt;
        boolean isIncremental = options.incremental;

        // Region and save-gated files are read live, so first wait for every write the save queued
        flushChunkSaves(savedWorlds);
        recordTiming("chunk flush");
        drainQueuedWrites();
        long now = System.currentTimeMillis();
        frozenAt = storageTime(now);
        storageClockOffset = frozenAt - now;
        recordTiming("queued data flush");

        if (candidates == null) {
            candidates = listWorld(false);
        } else {
            List<WorldFile> found = candidates.scanDeferred();
            for (File gone : candidates.removedDirectories()) {
                result.deletedFiles.add(FileUtils.getRelativePath(gone) + "/");
            }
            Path world = options.world.toPath().toAbsolutePath().normalize();
            found.addAll(candidates.scanCreated(f -> SaveGatedFiles.isSaveGated(f, world)));
            candidates.removeMatching(options.excludedBackupFiles, options.world.getName(), found);
        }
        if (options.onlyClaimed) keepClaimedRegions(candidates);
        // Globbed here rather than before the snapshot, so large folders don't stall the server thread.
        addAdditionalFiles(candidates, options.world);
        recordTiming("file scan", candidates.count() + " files");
        LOGGER.info("Performing {} backup of {} files...", isIncremental ? "incremental" : "full", candidates.count());
        if (isIncremental) {
            throw new UnsupportedOperationException("Incremental backups are not supported yet");
        } else {
            doArchiveSave(universe, candidates, result);
        }
        recordTiming("save");
        lastSuccessfulBackup = startedAtInstant;
    }

    private void doSnapshotSave(Universe universe) {
        // implement in future PR
    }

    private void doArchiveSave(Universe universe, BackupCandidates candidates, BackupResult.Save result)
            throws IOException {
        File destination = prepareDestination(backupName, ".zip");
        temporary = FileUtils.createSaveTemporary(destination.toPath().toAbsolutePath()).toFile();

        compressor.createOutputStream(temporary);
        ArchiveStore.writeMetadata(
                compressor,
                universe.getUUID().toString(),
                options.createdAt.toEpochMilli(),
                options.customName != null);

        List<WorldFile> files = candidates.getFiles();
        // Palettized's z files go last, because they are only trimmed when the r file of their region is
        files.sort(Comparator.comparing(f -> f.isRegionFile() && f.name().startsWith("z.")));
        Path world = options.world.toPath().toAbsolutePath().normalize();
        int fileSize = files.size();
        long logTimer = System.currentTimeMillis();

        int regionCount = 0;
        int chunkCount = 0;
        boolean hasWorldMetadata = false;

        List<String> changed = result.changedFiles;
        List<String> liveChanged = result.liveFilesChanged;
        InputStream spoolInput = null;
        if (spool != null) {
            spoolChannel = FileChannel.open(spool.toPath(), StandardOpenOption.READ);
            spoolInput = Channels.newInputStream(spoolChannel);
        }

        for (int i = 0; i < fileSize; i++) {
            WorldFile file = files.get(i);
            cancellation.check();
            // Restore expects run-folder-relative entries i.e. saves/<world>/level.dat
            // not world-relative ones, so the world name prefix must be kept.
            String entry = FileUtils.getRelativePath(file.backing());

            if (i == fileSize - 1 || System.currentTimeMillis() >= logTimer) {
                logTimer = System.currentTimeMillis() + 5000;
                LOGGER.info(
                        "[{} | {}%]: {}",
                        i,
                        StringUtils.formatDouble00((i / (double) fileSize) * 100D),
                        file.backing().getAbsolutePath());
            }

            if (deletedBeforeArchive.contains(file)) continue;

            List<ChunkDimPos> claims = options.onlyClaimed && options.writeOnlyClaimedChunks ? getClaims(file) : null;
            for (boolean retried = false;; retried = true) {
                try {
                    int chunks = archiveFile(file, entry, claims, world, spoolInput, result);
                    if (chunks != NOT_ARCHIVED) result.newFiles++;
                    hasWorldMetadata |= isArchivedWorldMetadata(file, entry, world);
                    // Palettized's z files have the same chunks as its r files
                    if (chunks > 0 && file.name().startsWith("r.")) {
                        regionCount++;
                        chunkCount += chunks;
                    }
                    break;
                } catch (IOException e) {
                    if (!wasDeleted(e, file.backing())) throw e;
                    // A mod replacing the file with a delete and a rename leaves it missing for a moment
                    if (retried || !reappeared(file.backing())) {
                        result.deletedFiles.add(entry);
                        break;
                    }
                }
            }
        }

        if (options.onlyClaimed) {
            LOGGER.info("Backed up {} regions containing {} claimed chunks", regionCount, chunkCount);
        }
        logWritesDuringBackup(result);
        if (!changed.isEmpty()) {
            LOGGER.warn(
                    "{} files changed during the backup, so their copies in it may be inconsistent: {}",
                    changed.size(),
                    nameSome(changed));
        }
        if (!result.deletedFiles.isEmpty()) {
            LOGGER.warn(
                    "{} files were deleted during the backup and are not in it: {}",
                    result.deletedFiles.size(),
                    nameSome(result.deletedFiles));
        }
        if (!liveChanged.isEmpty()) {
            LOGGER.warn(
                    "{} files from live_backup_files changed during the backup, so their copies in it may be inconsistent. Use excluded_backup_files to leave them out: {}",
                    liveChanged.size(),
                    nameSome(liveChanged));
        }
        if (!hasWorldMetadata) {
            // Restoring needs one of them, so publishing the archive would only pass off an unusable backup
            throw new IOException("Neither level.dat nor level.dat_old could be backed up from " + options.world);
        }

        try {
            compressor.close();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        Path temporaryPath = temporary.toPath();
        Path destinationPath = destination.toPath();

        cancellation.check();
        if (options.overwrite) {
            if (destination.exists()
                    && Files.getFileAttributeView(destinationPath, PosixFileAttributeView.class) != null) {
                if (!Files.isRegularFile(destinationPath))
                    throw new IllegalStateException("Destination is not a regular file");
                Files.setPosixFilePermissions(temporaryPath, Files.getPosixFilePermissions(destinationPath));
            }

            Files.move(
                    temporaryPath,
                    destinationPath,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } else {
            // ATOMIC_MOVE may replace an existing file even without REPLACE_EXISTING.
            Files.move(temporaryPath, destinationPath);
        }

        result.bytes = FileUtils.getSize(destination);
        result.destination = destination;
    }

    private void cleanup() {
        try {
            cancellation.disable();
        } catch (Exception e) {
            LOGGER.error("Failed to disable cancellation", e);
        }

        try {
            compressor.close();
        } catch (Exception e) {
            LOGGER.error("Failed to close compressor", e);
        }

        try {
            if (temporary != null) Files.deleteIfExists(temporary.toPath());
        } catch (IOException e) {
            LOGGER.warn("Could not delete partial archive {}", temporary, e);
        }

        try {
            if (playerFiles != null) playerFiles.close();
        } catch (IOException e) {
            LOGGER.warn("Could not close backup snapshot {}", spool, e);
        }

        try {
            // Before the temp folder goes: Windows cannot delete an open file.
            if (spoolChannel != null) spoolChannel.close();
        } catch (IOException e) {
            LOGGER.warn("Could not close backup snapshot {}", spool, e);
        }

        try {
            if (tempFolder != null) FileUtils.delete(tempFolder);
        } catch (RuntimeException e) {
            LOGGER.warn("Could not delete temporary backup folder {}", tempFolder, e);
        }

        try {
            // A no-op when a newer backup has suspended saving since, which restores the original states itself.
            resumeWorldSaving(this);
        } catch (RuntimeException e) {
            LOGGER.warn("Could not restore world saving", e);
        }

        cancellation.clear();
        snapshot.clear();
        spool = null;
        spoolChannel = null;
        playerFiles = null;
        live = LiveFiles.NONE;
        deletedBeforeArchive.clear();
        serverFiles.clear();
        copiedUpFront.clear();
        savedWorlds = new WorldServer[0];
        dimToRegionToChunkPos.clear();
        untrimmedRegions.clear();
        timings.clear();
        timingDetails.clear();
        candidates = null;
        backupName = null;
        tempFolder = null;
    }

    private void recordTiming(String phase) {
        long now = System.nanoTime();
        long deltaTime = now - timing;
        timings.put(phase, Duration.ofNanos(deltaTime));
        timing = now;
    }

    private void recordTiming(String phase, String detail) {
        recordTiming(phase);
        timingDetails.put(phase, detail);
    }

    private void logTiming(String stage) {
        StringBuilder timings = new StringBuilder();
        for (Map.Entry<String, Duration> entry : this.timings.entrySet()) {
            if (timings.length() > 0) timings.append("; ");
            timings.append(entry.getKey()).append('=').append(entry.getValue().toMillis()).append(" ms");
            String detail = timingDetails.get(entry.getKey());
            if (detail != null) timings.append(" (").append(detail).append(')');
        }
        LOGGER.info(
                "Backup {} timing: started={}; total={} ms; {}",
                stage,
                startedAtInstant,
                (System.nanoTime() - startedAt) / 1_000_000L,
                timings);
    }

    /** Adds everything matched by the configured additional_backup_files, minus the exclusions. */
    private void addAdditionalFiles(BackupCandidates candidates, File world) throws IOException {
        for (String pattern : options.additionalBackupFiles) {
            List<File> matchedFiles = FileUtils.findMatching(
                    pattern.replace("$WORLDNAME", world.getName()),
                    options.backupsDirectory.toPath(),
                    BACKUP_TEMP_FOLDER.toPath());

            for (File match : matchedFiles) {
                if (match.getName().equals(ICompress.BACKUP_METADATA_ENTRY)) continue;
                candidates.addFile(match);
            }
        }
        // The world was filtered before the snapshot; filtering it again would repeat its warnings
        candidates.removeMatchingAdditional(options.excludedBackupFiles, world.getName());
    }

    private File prepareDestination(String filename, String extension) {
        // when the filename ends with an extension
        // it's already been verified (custom names) and therefore we can just return a new file at the destination
        if (filename.endsWith(extension)) return new File(options.getWorldBackupDirectory(), filename);

        return FileUtils.getFileWithoutCollision(
                options.getWorldBackupDirectory(),
                filename,
                extension,
                FileUtils.INCREMENTAL_APPEND);
    }

    /**
     * The world's files plus the ranks files, minus the exclusions. Deferring leaves region files and save-gated
     * folders for {@link BackupCandidates#scanDeferred}, so the server thread lists only what it may have to copy.
     */
    private BackupCandidates listWorld(boolean defer) throws IOException {
        BackupCandidates candidates = BackupCandidates.scanWorld(
                options.world,
                options.backupsDirectory,
                !options.incremental,
                defer ? (dimension, local) -> SaveGatedFiles.isDeferredDirectory(dimension, local)
                        || live.containsFolder(dimension, local) : null,
                defer ? SaveGatedFiles::maySaveInto : null);

        for (String name : new String[] { "ranks.txt", "players.txt" }) {
            File file = new File(ServerUtilities.SERVER_FOLDER, name);
            if (file.isFile()) {
                candidates.addFile(file);
                serverFiles.add(file);
            }
        }
        if (options.excludeZoneMaps) {
            candidates.skipDeferred(BackupRoutine::isZoneMapFolder);
            // Also when the scan had to list them itself, such as through a link
            candidates.keep(f -> !isZoneMap(f));
        }
        candidates.removeMatching(options.excludedBackupFiles, options.world.getName());
        return candidates;
    }

    /** Whether this was the world's own level.dat or level.dat_old, archived non-empty as restoring requires. */
    private boolean isArchivedWorldMetadata(WorldFile file, String entry, Path world) {
        if (!file.backing().getName().startsWith("level.dat")) return false;
        Path path = file.backing().toPath().toAbsolutePath().normalize();
        if (!path.equals(world.resolve("level.dat")) && !path.equals(world.resolve("level.dat_old"))) return false;
        SpoolEntry captured = snapshot.get(entry);
        return (captured != null ? captured.entry.getSize() : file.backing().length()) > 0;
    }

    private static boolean isZoneMapFolder(String dimension, String local) {
        return BackupCandidates.OVERWORLD.equals(dimension)
                && (local.equals(ZONE_MAPS) || local.startsWith(ZONE_MAPS + "/"));
    }

    private static boolean isZoneMap(WorldFile file) {
        return BackupCandidates.OVERWORLD.equals(file.dimension) && file.relativePath().startsWith(ZONE_MAPS + "/");
    }

    /** Keeps misc files and region files with claims in them. */
    private void keepClaimedRegions(BackupCandidates candidates) {
        Set<String> unknownDimensions = new HashSet<>();
        candidates.keep(f -> {
            // don't remove misc files
            if (f.kind() == WorldFile.Kind.MISC) return true;
            // Claims are keyed by dimension folder, so a folder that no registered dimension resolves to can't be
            // matched to its claims. Keep its regions whole rather than dropping claimed chunks.
            if (!isKnownDimension(f.dimension)) {
                unknownDimensions.add(f.dimension);
                return true;
            }
            return getClaims(f) != null;
        });

        for (String dimension : unknownDimensions) {
            LOGGER.warn("Cannot identify dimension for region files in {}; copying them unchanged", dimension);
        }
    }

    /**
     * Copies the files mods may rewrite while the archive is being written, so the backup sees them as they were while
     * world saving was suspended, and returns how many bytes that took. Save-gated files are read live instead.
     */
    private long snapshotFiles(BackupCandidates candidates, List<String> deleted) throws IOException {
        Predicate<WorldFile> needsSnapshot = snapshotSelector(
                options.world.toPath().toAbsolutePath().normalize(),
                candidates,
                serverFiles,
                live);

        File spoolFile = new File(FileUtils.ensureExists(new File(tempFolder, "snapshot")), "world-data.bin");
        byte[] buffer = new byte[64 * 1024];
        // Counts what was written, since a copy cut short by a deletion leaves bytes behind
        CountingOutputStream output = new CountingOutputStream(
                new BufferedOutputStream(Files.newOutputStream(spoolFile.toPath()), buffer.length));
        try (OutputStream closing = output) {
            for (WorldFile file : candidates.getFiles(needsSnapshot)) {
                ZipEntry captured = new ZipEntry(FileUtils.getRelativePath(file.backing()));
                try {
                    captureFile(file, captured, output, buffer);
                } catch (NoSuchFileException e) {
                    deletedBeforeArchive.add(file);
                    deleted.add(captured.getName());
                    continue;
                }
                snapshot.put(captured.getName(), new SpoolEntry(captured, output.getByteCount() - captured.getSize()));
            }
        }
        spool = spoolFile;
        return output.getByteCount();
    }

    /**
     * Which listed files the snapshot copies: misc world files that aren't save-gated or live, and the server files.
     * Player files are left to {@link PlayerFileGuard}.
     */
    static Predicate<WorldFile> snapshotSelector(Path world, BackupCandidates candidates, Set<File> serverFiles,
            LiveFiles live) throws IOException {
        Path realWorld = world.toRealPath();
        // By the parent's path string, since building a normalized Path per file costs more than the lookup saves
        Map<String, Boolean> worldDirectories = new HashMap<>();
        return f -> {
            if (f.kind() != WorldFile.Kind.MISC) return false;
            if (f.dimension == null) return serverFiles.contains(f.backing());
            if (FileUtils.isRegionFile(f.backing()) || PlayerFileGuard.isPlayerFile(f) || live.contains(f, world)) {
                return false;
            }
            if (!SaveGatedFiles.isSaveGated(f, world) || candidates.isLink(f)) return true;
            // Candidates follow links, so confirm this really is the world's own file and not a link elsewhere
            return !worldDirectories.computeIfAbsent(f.backing().getAbsoluteFile().getParent(), parent -> {
                try {
                    Path dir = Paths.get(parent).normalize();
                    return dir.toRealPath().equals(realWorld.resolve(world.relativize(dir)));
                } catch (IOException e) {
                    return false;
                }
            });
        };
    }

    /**
     * Appends a copy of the file that did not change while it was read, and returns how many bytes that took. A file
     * that changed since it was listed is copied once more; the rejected bytes stay behind in the spool, unreferenced.
     */
    static long captureFile(WorldFile file, ZipEntry captured, OutputStream output, byte[] buffer) throws IOException {
        long appended = 0;
        // The time from the listing costs nothing; looking it up again before each copy would slow the server thread.
        long before = file.mtime();
        for (boolean retried = false;; retried = true) {
            captured.setTime(before);
            try {
                copySnapshotFile(file.backing(), captured, output, buffer);
            } catch (NoSuchFileException missing) {
                // Back already if a mod replaced it with a delete and a rename. No wait: this may be the server thread.
                if (retried || !file.backing().exists()) throw missing;
                before = file.currentMtime();
                continue;
            }
            appended += captured.getSize();
            long after;
            try {
                after = file.currentMtime();
            } catch (NoSuchFileException deletedAfterCopy) {
                file.copiedModified = before;
                return appended;
            }
            if (after == before) {
                file.copiedModified = before;
                return appended;
            }
            // Size and checksum cannot tell a same-length rewrite from an untouched file; only the time can.
            if (retried || !file.isListed()) {
                throw new IOException("File changed during backup snapshot: " + file.backing());
            }
            before = after;
        }
    }

    /**
     * Whether a copy failed because the file was deleted since it was listed. On Windows a deleted file can linger,
     * refusing to open, until every handle on it is closed.
     */
    static boolean wasDeleted(IOException e, File file) {
        return e instanceof NoSuchFileException
                || (e instanceof FileNotFoundException || e instanceof AccessDeniedException) && !file.exists();
    }

    /** Whether a file found deleted is there again after a moment, as when a mod replaced it. */
    static boolean reappeared(File file) throws InterruptedIOException {
        if (file.exists()) return true;
        try {
            Thread.sleep(REPLACE_WAIT_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Backup cancelled");
        }
        return file.exists();
    }

    /** Appends the file to the spool and records its size and checksum on {@code captured}. */
    static void copySnapshotFile(File file, ZipEntry captured, OutputStream output, byte[] buffer) throws IOException {
        try (FileChannel channel = FileChannel.open(file.toPath(), StandardOpenOption.READ)) {
            // A directory listing can report a stale size while another writer has the file open; ask the handle.
            captured.setSize(channel.size());
            CheckedInputStream input = new CheckedInputStream(Channels.newInputStream(channel), new CRC32());
            try {
                ICompress.copyExactly(input, output, captured.getSize(), buffer);
            } catch (EOFException shrunk) {
                // copyExactly reports this as a truncated snapshot, but here it is the live file that shrank
                throw new IOException("File shrank during backup snapshot: " + file, shrunk);
            }
            if (input.read() != -1) throw new IOException("File grew during backup snapshot: " + file);
            captured.setCrc(input.getChecksum().getValue());
        }
    }

    static final class SpoolEntry {

        final ZipEntry entry;
        final long offset;

        SpoolEntry(ZipEntry entry, long offset) {
            this.entry = entry;
            this.offset = offset;
        }
    }

    /**
     * Lists the files copied up front that something wrote during the backup. Those writes are harmless here, but every
     * writer behind them must be guarded before the up-front copy can go. Only in the debug log unless asked for.
     */
    private void logWritesDuringBackup(BackupResult.Save result) {
        List<String> written = result.writtenFiles;
        copiedUpFront.forEach((entry, file) -> {
            try {
                if (file.currentMtime() != file.copiedModified) written.add(entry);
            } catch (NoSuchFileException deleted) {
                written.add(entry);
            } catch (IOException e) {
                LOGGER.debug("Could not check whether {} changed during the backup", file.backing(), e);
            }
        });
        if (playerFiles != null) result.playerFilesCopiedBeforeWrite = playerFiles.copiedBeforeWrite();

        Level level = options.logWrites ? Level.INFO : Level.DEBUG;
        if (!written.isEmpty()) {
            LOGGER.log(
                    level,
                    "{} files the backup copied up front were written or deleted while it ran, outside world saves. It has their earlier copies: {}",
                    written.size(),
                    nameFolders(written));
        }
        if (result.playerFilesCopiedBeforeWrite > 0) {
            LOGGER.log(
                    level,
                    "The backup copied {} player files right before they were written",
                    result.playerFilesCopiedBeforeWrite);
        }
    }

    /** Names the folders the entries are in, largest first, or the entry itself when it is alone in its folder. */
    static String nameFolders(List<String> entries) {
        Map<String, List<String>> folders = new HashMap<>();
        for (String entry : entries) {
            folders.computeIfAbsent(entry.substring(0, entry.lastIndexOf('/') + 1), f -> new ArrayList<>()).add(entry);
        }
        List<Map.Entry<String, List<String>>> sorted = new ArrayList<>(folders.entrySet());
        sorted.sort(
                Comparator.comparingInt((Map.Entry<String, List<String>> f) -> -f.getValue().size())
                        .thenComparing(Map.Entry::getKey));
        List<String> named = new ArrayList<>();
        for (Map.Entry<String, List<String>> folder : sorted) {
            List<String> files = folder.getValue();
            named.add(files.size() == 1 ? files.get(0) : folder.getKey() + " (" + files.size() + " files)");
        }
        return nameSome(named);
    }

    private static String nameSome(List<String> entries) {
        String named = String.join(", ", entries.subList(0, Math.min(entries.size(), CHANGED_FILES_NAMED)));
        return entries.size() > CHANGED_FILES_NAMED ? named + ", ..." : named;
    }

    /** The time on the clock of the world's storage, read from a file made for it, or {@code now} if that fails. */
    private long storageTime(long now) {
        Path probe = null;
        try {
            probe = Files.createTempFile(options.world.toPath(), ".serverutilities-clock-", ".tmp");
            return Files.getLastModifiedTime(probe).toMillis();
        } catch (IOException e) {
            LOGGER.debug("Could not read the clock of the world's storage", e);
            return now;
        } finally {
            if (probe != null) {
                try {
                    Files.deleteIfExists(probe);
                } catch (IOException e) {
                    LOGGER.warn("Could not delete {}", probe, e);
                }
            }
        }
    }

    /**
     * Whether a world file read live was written after world saving was suspended, when nothing should write it. Region
     * files are left out: loading a chunk can create an empty one.
     */
    private boolean changedWhileFrozen(WorldFile file) {
        if (file.kind() != WorldFile.Kind.MISC || file.dimension == null) return false;
        long modified;
        try {
            modified = file.currentMtime();
        } catch (NoSuchFileException deleted) {
            return true;
        } catch (IOException e) {
            LOGGER.debug("Could not check whether {} changed during the backup", file.backing(), e);
            return false;
        }
        // A time in the future says more about the clock than about the file
        return modified > frozenAt && modified <= System.currentTimeMillis() + storageClockOffset;
    }

    /** The claimed chunks inside this region file, or null if it is not a region file or holds no claims. */
    private List<ChunkDimPos> getClaims(WorldFile file) {
        if (file.kind() != WorldFile.Kind.REGION) return null;
        Map<String, List<ChunkDimPos>> regions = dimToRegionToChunkPos.get(file.dimension);
        return regions == null ? null : regions.get(file.regionName());
    }

    /** A DIM folder is only known if a registered dimension saves there, the name alone says nothing. */
    private boolean isKnownDimension(String dimension) {
        return BackupCandidates.OVERWORLD.equals(dimension) || dimToRegionToChunkPos.containsKey(dimension);
    }

    /**
     * Maps every registered dimension to the folder its provider saves in
     */
    private static Map<Integer, String> resolveDimensionFolders() {
        Map<Integer, String> folders = new HashMap<>();
        for (int dimension : DimensionManager.getStaticDimensionIDs()) {
            try {
                String folder = DimensionManager.createProviderFor(dimension).getSaveFolder();
                folders.put(dimension, folder == null ? BackupCandidates.OVERWORLD : folder);
            } catch (RuntimeException e) {
                // Leave it unresolved rather than failing every claim-only backup; its regions are kept whole.
                LOGGER.warn("Cannot resolve save folder for dimension {}; keeping its regions unchanged", dimension, e);
            }
        }
        return folders;
    }

    /**
     * Adds one world file to the archive. Returns how many claimed chunks a trimmed region kept, 0 for a file added
     * whole, or {@link #NOT_ARCHIVED} for a claimed region without claimed chunks.
     */
    private int archiveFile(WorldFile file, String entry, @Nullable List<ChunkDimPos> claims, Path world,
            @Nullable InputStream spoolInput, BackupResult.Save result) throws IOException {
        if (claims != null) {
            int chunks = file.isPalettized() ? archiveClaimedPalettizedChunks(file, entry, claims)
                    : archiveClaimedChunks(file, entry, claims);
            if (chunks == 0) return NOT_ARCHIVED;
            if (chunks > 0) return chunks;
        }

        SpoolEntry captured = snapshot.get(entry);
        if (captured != null) {
            copiedUpFront.put(entry, file);
        } else if (playerFiles != null) {
            captured = playerFiles.entry(file);
            // The hooks copy a player's files before each write they see, so this one was written without them
            if (captured != null && file.isListed() && file.copiedModified != file.mtime()) {
                result.changedFiles.add(entry);
            }
        }
        if (captured == null) {
            compressor.addFileToArchive(file.backing(), entry);
            // Read live on the promise that nothing rewrites it; say so if that was wrong
            if (spool != null && !SaveGatedFiles.mayChange(file, world) && changedWhileFrozen(file)) {
                (live.contains(file, world) ? result.liveFilesChanged : result.changedFiles).add(entry);
            }
        } else {
            spoolChannel.position(captured.offset);
            compressor.addStreamToArchive(spoolInput, new ZipEntry(captured.entry));
        }
        return 0;
    }

    /**
     * Adds only the claimed chunks of a region, and returns how many there were, or {@link #UNTRIMMABLE} for a region
     * to add whole. Works on a copy: RegionFile opens read-write, so it would create a region deleted meanwhile and pad
     * a malformed one.
     */
    private int archiveClaimedChunks(WorldFile file, String entry, List<ChunkDimPos> claims) throws IOException {
        File source = Files.createTempFile(tempFolder.toPath(), "region-", ".mca").toFile();
        File trimmed = Files.createTempFile(tempFolder.toPath(), "claimed-", ".mca").toFile();
        try {
            try (InputStream input = ICompress.openForReading(file.backing());
                    OutputStream output = Files.newOutputStream(source.toPath())) {
                ICompress.copyInterruptibly(input, output);
            }
            if (!canTrimRegion(file.backing(), source.length())) return UNTRIMMABLE;

            int chunks;
            try (WorldRegion region = new WorldRegion(source, file.dimension);
                    WorldRegion claimed = new WorldRegion(trimmed, file.dimension)) {
                chunks = region.copyTo(claimed, claims);
            }
            if (chunks > 0) compressor.addFileToArchive(trimmed, entry);
            return chunks;
        } finally {
            Files.deleteIfExists(source.toPath());
            Files.deleteIfExists(trimmed.toPath());
        }
    }

    private int archiveClaimedPalettizedChunks(WorldFile file, String entry, List<ChunkDimPos> claims)
            throws IOException {
        // A whole r file with a trimmed z file would restore the unclaimed chunks as air
        File region = new File(file.backing().getParentFile(), file.regionName());
        if (!OtherMods.isPalettizedLoaded() || untrimmedRegions.contains(region)) return UNTRIMMABLE;

        List<ChunkCoordIntPair> positions = new ArrayList<>();
        for (ChunkDimPos claim : claims) positions.add(new ChunkCoordIntPair(claim.posX, claim.posZ));

        File trimmed = Files.createTempFile(tempFolder.toPath(), "claimed-", ".palettized").toFile();
        try {
            int chunks;
            try {
                chunks = PalettizedChunks.copyChunks(file.backing(), positions, trimmed);
            } catch (IOException e) {
                LOGGER.warn("Cannot trim {}; copying it unchanged", file.backing(), e);
                untrimmedRegions.add(region);
                return UNTRIMMABLE;
            }
            if (chunks > 0) compressor.addFileToArchive(trimmed, entry);
            return chunks;
        } finally {
            Files.deleteIfExists(trimmed.toPath());
        }
    }

    private static boolean canTrimRegion(File region, long size) {
        if (size >= 8192 && size % 4096 == 0) return true;
        LOGGER.warn("Cannot trim malformed region {}; copying it unchanged", region);
        return false;
    }

    /**
     * Waits for the chunk writes queued before saving was suspended. Runs on the worker, so it leaves
     * {@code levelSaving} alone; with saving suspended nothing queues more.
     */
    static void flushChunkSaves(WorldServer[] worlds) throws InterruptedException {
        // Let the IO thread finish first: concurrent writers can commit older chunk data last.
        ThreadedFileIOBase.threadedIOInstance.waitForFinish();
        for (WorldServer world : worlds) {
            if (world == null || world.theChunkProviderServer == null) continue;
            // Vanilla can remove a loader just after new work is submitted to it. Drain that stranded work too.
            world.theChunkProviderServer.saveExtraData();
        }
        ThreadedFileIOBase.threadedIOInstance.waitForFinish();
    }

    /** Reports retained Hodgepodge failures without requiring that mod, or its newer flush API. */
    private static void drainQueuedWrites() throws Exception {
        ThreadedFileIOBase.threadedIOInstance.waitForFinish();
        if (!OtherMods.isHodgepodgeLoaded()) return;
        Class<?> tweaks;
        try {
            tweaks = Class.forName("com.mitchej123.hodgepodge.config.TweaksConfig");
        } catch (ClassNotFoundException e) {
            return;
        }
        try {
            if (!tweaks.getField("threadedWorldDataSaving").getBoolean(null)) return;
        } catch (NoSuchFieldException e) {
            return;
        }
        flushWorldDataSaver(Class.forName("com.mitchej123.hodgepodge.util.WorldDataSaver"));
    }

    static void flushWorldDataSaver(Class<?> saver) throws Exception {
        Method flush;
        try {
            flush = saver.getMethod("flush");
        } catch (NoSuchMethodException e) {
            LOGGER.warn(
                    "Hodgepodge WorldDataSaver has no flush(); queued writes drained, but write failures cannot be confirmed");
            return;
        }
        try {
            flush.invoke(saver.getField("INSTANCE").get(null));
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw new IllegalStateException(cause);
        }
    }

    private static String determineBackupName(Options options) {
        String backupName = options.customName;
        if (options.incremental) return backupName;
        if (backupName == null) backupName = "";
        boolean overwrite = options.overwrite;
        ZonedDateTime createdAt = options.createdAt.atZone(ZoneId.systemDefault());

        if (backupName.isEmpty()) {
            if (overwrite) throw new IllegalArgumentException("Overwrite requires a custom backup name");
            // set the backup name without extension so that prepareDestination can find a non-conflicting destination
            backupName = createdAt.format(DATE_FORMATTER);
        } else {
            validateBackupName(backupName);
            backupName += ".zip";
            Path destinationPath = getDestinationPath(options, backupName, overwrite);
            if (Files.exists(destinationPath, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isRegularFile(destinationPath, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException("Backup destination must be a regular file");
            }
        }

        return backupName;
    }

    private static @NotNull Path getDestinationPath(Options options, String backupName, boolean overwrite) {
        File destination = new File(options.getWorldBackupDirectory(), backupName);
        if (!overwrite && destination.exists()) {
            throw new IllegalArgumentException(
                    "Backup already exists: " + backupName + ". Use =overwrite to replace it explicitly");
        }
        if (!destination.getParentFile().equals(options.backupsDirectory)) {
            throw new IllegalArgumentException("Backup destination must be in the backups directory");
        }
        return destination.toPath();
    }

    private static void validateBackupName(String name) {
        if (name == null || name.chars().anyMatch(c -> c < 32 || c == 127 || "\\/:*?\"<>|".indexOf(c) >= 0)) {
            throw new IllegalArgumentException(
                    "Backup name must be a filename without path separators or reserved characters");
        }
    }

    @Builder
    public static final class Options {

        public File backupsDirectory;
        public File world;
        public boolean onlyClaimed;
        public boolean writeOnlyClaimedChunks;
        public boolean incremental;
        public boolean snapshotMetaFiles;
        public boolean useSeparateThread;
        public boolean silent;
        public String customName;
        public boolean overwrite;
        public Instant createdAt;
        public List<String> additionalBackupFiles;
        public List<String> excludedBackupFiles;
        public List<String> liveBackupFiles;
        public boolean excludeZoneMaps;
        public boolean logWrites;

        public static Options fromConfig() {
            return Options.builder().backupsDirectory(getDefaultBackupFolder())
                    .world(DimensionManager.getCurrentSaveRootDirectory())
                    .onlyClaimed(backups.only_backup_claimed_chunks)
                    .writeOnlyClaimedChunks(!backups.backup_entire_regions_with_claims)
                    .snapshotMetaFiles(!backups.prefer_speed_over_backup_consistency)
                    .useSeparateThread(backups.use_separate_thread)
                    .additionalBackupFiles(Arrays.asList(backups.additional_backup_files))
                    .excludedBackupFiles(Arrays.asList(backups.excluded_backup_files))
                    .liveBackupFiles(Arrays.asList(backups.live_backup_files))
                    .excludeZoneMaps(!backups.backup_buildcraft_zone_maps).overwrite(false)
                    .silent(backups.silent_backup).logWrites(debugging.log_backup_writes).createdAt(Instant.now())
                    .build();
        }

        public File getWorldBackupDirectory() {
            if (incremental) return new File(backupsDirectory, world.getName());
            return backupsDirectory;
        }
    }
}
