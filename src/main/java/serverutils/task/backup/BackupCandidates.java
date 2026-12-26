package serverutils.task.backup;

import static serverutils.ServerUtilities.LOGGER;

import java.io.File;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import javax.annotation.Nullable;

import lombok.RequiredArgsConstructor;
import serverutils.lib.util.FileUtils;
import serverutils.lib.util.compression.ICompress;

@RequiredArgsConstructor
public class BackupCandidates {

    public static final String OVERWORLD = "overworld";

    private final List<WorldFile> additionalFiles = new ArrayList<>();
    private final Map<String, List<WorldFile>> filesByDimension = new HashMap<>();

    /** Real paths of the directories currently being scanned, from the world root down to the current one. */
    private final Set<Path> ancestors = new HashSet<>();
    /** Absolute paths of every candidate, so the same file is never introduced twice. */
    private final Set<Path> known = new HashSet<>();
    /** Candidates that are links to a file, not files of their own. The scan already knows, so nothing re-checks. */
    private final Set<File> links = new HashSet<>();

    private final boolean relativeToWorld;

    private File scanRoot;
    private Path realRoot;
    private List<Path> storage;

    /** Decides which directories {@link #scanDeferred} lists instead of the first scan. */
    @Nullable
    private BiPredicate<String, String> deferral;
    private final List<Deferred> deferred = new ArrayList<>();
    private final List<File> removed = new ArrayList<>();
    /** Decides which listed directories {@link #scanCreated} lists again. */
    @Nullable
    private BiPredicate<String, String> relist;
    private final List<Deferred> relisted = new ArrayList<>();
    /** Where {@link #scanDeferred} collects what it finds, null outside of it. */
    @Nullable
    private List<WorldFile> found;

    public static BackupCandidates scanWorld(File dir, File backups, boolean relativeToWorld) throws IOException {
        return scanWorld(dir, backups, relativeToWorld, null);
    }

    /**
     * Like {@link #scanWorld(File, File, boolean)}, but leaves every directory {@code deferral} accepts unlisted, so
     * {@link #scanDeferred} can list them later, off the server thread. {@code deferral} is given the dimension and the
     * directory's path below the dimension root, with / separators. Dimension folders are never deferred, and neither
     * is a directory reached through a link: its files may not be the world's own.
     */
    public static BackupCandidates scanWorld(File dir, File backups, boolean relativeToWorld,
            @Nullable BiPredicate<String, String> deferral) throws IOException {
        return scanWorld(dir, backups, relativeToWorld, deferral, null);
    }

    /**
     * Like {@link #scanWorld(File, File, boolean, BiPredicate)}, and remembers the directories {@code relist} accepts,
     * given the same arguments, so {@link #scanCreated} can look for files added to them since.
     */
    public static BackupCandidates scanWorld(File dir, File backups, boolean relativeToWorld,
            @Nullable BiPredicate<String, String> deferral, @Nullable BiPredicate<String, String> relist)
            throws IOException {
        if (!dir.exists()) {
            throw new IllegalArgumentException("World does not exist: " + dir);
        }
        if (!new File(dir, "level.dat").exists()) {
            throw new IllegalArgumentException("World is invalid: " + dir);
        }
        List<Path> storage = FileUtils.resolveRealPaths(backups.toPath(), BackupRoutine.BACKUP_TEMP_FOLDER.toPath());
        if (FileUtils.isInsideAny(dir.toPath().toRealPath(), storage)) {
            throw new IOException("Backup and temporary storage must not contain the world directory: " + dir);
        }
        BackupCandidates candidates = new BackupCandidates(relativeToWorld);
        candidates.scanRoot = dir;
        candidates.realRoot = dir.toPath().toRealPath();
        candidates.storage = storage;
        candidates.deferral = deferral;
        candidates.relist = relist;
        candidates.scan(dir, candidates.realRoot, dir, OVERWORLD);
        return candidates;
    }

    /** How many directories the scan left for {@link #scanDeferred}. */
    public int deferredCount() {
        return deferred.size();
    }

    /** Drops the deferred directories {@code skip} accepts, given the same arguments as the deferral, unlisted. */
    public void skipDeferred(BiPredicate<String, String> skip) {
        deferred.removeIf(d -> skip.test(d.dimension, relativize(d.dimensionRoot, d.directory)));
    }

    /** The deferred directories {@link #scanDeferred} found deleted. */
    public List<File> removedDirectories() {
        return removed;
    }

    /**
     * Lists the directories the first scan left, and returns the files found there. A deferred directory deleted since
     * the first scan is skipped and listed in {@link #removedDirectories}.
     */
    public List<WorldFile> scanDeferred() throws IOException {
        found = new ArrayList<>();
        try {
            for (Deferred directory : deferred) {
                // Restores the path down to the directory, so a link inside it can't lead back up the tree
                ancestors.clear();
                ancestors.addAll(directory.ancestors);
                try {
                    scan(directory.directory, directory.real, directory.dimensionRoot, directory.dimension);
                } catch (NoSuchFileException gone) {
                    if (Files.exists(directory.directory.toPath())) throw gone;
                    removed.add(directory.directory);
                }
            }
            return found;
        } finally {
            found = null;
            ancestors.clear();
            deferred.clear();
        }
    }

    /**
     * Lists again the directories remembered by the first scan, and adds the files there that it didn't list and
     * {@code accept} takes, such as files a save queued before the scan has since created. Doesn't look into
     * subdirectories. Returns the files added.
     */
    public List<WorldFile> scanCreated(Predicate<WorldFile> accept) throws IOException {
        List<WorldFile> added = new ArrayList<>();
        try {
            for (Deferred directory : relisted) {
                try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory.real)) {
                    for (Path path : stream) {
                        WorldFile file = createdFile(directory, path);
                        if (file == null || !accept.test(file)) continue;
                        known.add(file.backing().toPath().toAbsolutePath().normalize());
                        filesByDimension.computeIfAbsent(directory.dimension, k -> new ArrayList<>()).add(file);
                        added.add(file);
                    }
                } catch (NoSuchFileException gone) {
                    // Removed since the first scan
                }
            }
            return added;
        } finally {
            relisted.clear();
        }
    }

    /** The world's own regular file at {@code path} if the first scan didn't list it, else null. */
    @Nullable
    private WorldFile createdFile(Deferred directory, Path path) throws IOException {
        String name = path.getFileName().toString();
        if (SaveGatedFiles.isSaveTemporary(name)) return null;
        File child = new File(directory.directory, name);
        try {
            if (known.contains(child.toPath().toAbsolutePath().normalize())) return null;
        } catch (InvalidPathException undecodable) {
            return null;
        }
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException gone) {
            return null;
        }
        if (!attributes.isRegularFile()) return null;
        WorldFile file = WorldFile.from(
                directory.dimension,
                directory.dimensionRoot,
                relativeToWorld ? scanRoot : directory.dimensionRoot,
                child);
        file.listedModified = attributes.lastModifiedTime().toMillis();
        file.worldRelative = relativeToWorld;
        return file;
    }

    public boolean isLink(WorldFile file) {
        return links.contains(file.backing());
    }

    /**
     * Introduces a file that is not part of the world scan (or ignores it if it is already a candidate). The entry is
     * named relative to the run folder.
     */
    public void addFile(File file) {
        if (!known.add(file.toPath().toAbsolutePath().normalize())) return;
        additionalFiles.add(new WorldFile(FileUtils.getRelativePath(file), file, WorldFile.Kind.MISC));
    }

    public void addFiles(Collection<File> files) {
        for (File file : files) addFile(file);
    }

    /** Returns the **FILES** (NO DIRECTORIES) for all files in a dimension **/
    public List<WorldFile> getFiles(String dimension) {
        List<WorldFile> files = filesByDimension.get(dimension);
        if (files != null) return Collections.unmodifiableList(files);

        if (dimension.equals(OVERWORLD) || dimension.startsWith("DIM")) {
            return Collections.emptyList();
        }

        return Collections.unmodifiableList(filesByDimension.getOrDefault("DIM" + dimension, Collections.emptyList()));
    }

    public int count() {
        return filesByDimension.values().stream().mapToInt(List::size).sum() + additionalFiles.size();
    }

    public List<WorldFile> getFiles() {
        return getFiles(worldFile -> true);
    }

    public List<WorldFile> getFiles(Predicate<WorldFile> predicate) {
        return Stream.concat(filesByDimension.values().stream().flatMap(Collection::stream), additionalFiles.stream())
                .filter(predicate).collect(Collectors.toList());
    }

    public Map<String, List<WorldFile>> getFilesByDimension() {
        Map<String, List<WorldFile>> unmodifiableMap = new HashMap<>();
        for (Map.Entry<String, List<WorldFile>> entry : filesByDimension.entrySet()) {
            unmodifiableMap.put(entry.getKey(), Collections.unmodifiableList(entry.getValue()));
        }
        return Collections.unmodifiableMap(unmodifiableMap);
    }

    public List<String> dimensions() {
        return new ArrayList<>(filesByDimension.keySet());
    }

    public List<WorldFile> getRegionFiles(String dimension) {
        return filter(dimension, WorldFile.Kind.REGION);
    }

    public List<WorldFile> getMiscFiles(String dimension) {
        return filter(dimension, WorldFile.Kind.MISC);
    }

    private List<WorldFile> filter(String dimension, WorldFile.Kind kind) {
        List<WorldFile> result = new ArrayList<>();
        for (WorldFile file : getFiles(dimension)) {
            if (file.kind() == kind) result.add(file);
        }
        return result;
    }

    public void remove(Predicate<WorldFile> predicate) {
        additionalFiles.removeIf(predicate);
        for (List<WorldFile> files : filesByDimension.values()) {
            files.removeIf(predicate);
        }
    }

    public void keep(Predicate<WorldFile> predicate) {
        additionalFiles.removeIf(f -> !predicate.test(f));
        for (List<WorldFile> files : filesByDimension.values()) {
            files.removeIf(f -> !predicate.test(f));
        }
    }

    /**
     * Removes every non-region candidate matched by any of {@code patterns}. {@code $WORLDNAME} is replaced with
     * {@code worldName}; a pattern without wildcards matches only that exact path, otherwise it is a glob. Each pattern
     * is tried against the file's path relative to the run folder and against its absolute path. Empty patterns are
     * ignored. Region files are never removed: which regions are backed up is decided by the chunk selection.
     */
    public void removeMatching(Collection<String> patterns, String worldName) {
        if (!patterns.isEmpty()) remove(excluded(patterns, worldName));
    }

    /** Like {@link #removeMatching}, but only for files introduced with {@link #addFile} (the world is left alone). */
    public void removeMatchingAdditional(Collection<String> patterns, String worldName) {
        if (!patterns.isEmpty()) additionalFiles.removeIf(excluded(patterns, worldName));
    }

    /** Like {@link #removeMatching}, but only among {@code files}, such as those {@link #scanDeferred} found. */
    public void removeMatching(Collection<String> patterns, String worldName, Collection<WorldFile> files) {
        if (patterns.isEmpty() || files.isEmpty()) return;
        Set<WorldFile> among = Collections.newSetFromMap(new IdentityHashMap<>());
        among.addAll(files);
        Predicate<WorldFile> excluded = excluded(patterns, worldName);
        remove(file -> among.contains(file) && excluded.test(file));
    }

    private Predicate<WorldFile> excluded(Collection<String> patterns, String worldName) {
        List<Predicate<Path>> matchers = new ArrayList<>();
        for (String pattern : patterns) {
            matchers.add(FileUtils.exactBackupMatcher(pattern.replace("$WORLDNAME", worldName)));
        }

        Path runFolder = Paths.get("").toAbsolutePath();
        Path levelDat = scanRoot == null ? null : scanRoot.toPath().resolve("level.dat").toAbsolutePath().normalize();
        return file -> {
            if (file.name().equals(ICompress.BACKUP_METADATA_ENTRY)) return true;
            if (file.isRegionFile()) return false;
            Path absolute = file.backing().toPath().toAbsolutePath().normalize();
            Path relative = runFolder.relativize(absolute);
            for (Predicate<Path> matcher : matchers) {
                if (matcher.test(relative) || matcher.test(absolute)) {
                    // A backup without level.dat cannot be restored
                    if (!absolute.equals(levelDat)) return true;
                    LOGGER.warn("Ignoring backup exclusion for {}, it is required to restore the world", relative);
                    return false;
                }
            }
            return false;
        };
    }

    /** {@code real} is the directory's real path, so it is resolved once and only where a link makes it differ. */
    private void scan(File directory, Path real, File dimensionRoot, String dimension) throws IOException {
        if (FileUtils.isInsideAny(real, storage)) return;

        if (!ancestors.add(real)) return;

        if (relist != null && found == null
                && relist.test(dimension, relativize(dimensionRoot, directory))
                && real.equals(realRoot.resolve(scanRoot.toPath().relativize(directory.toPath())))) {
            relisted.add(new Deferred(directory, real, dimensionRoot, dimension, Collections.emptyList()));
        }

        try {
            List<WorldFile> files = filesByDimension.computeIfAbsent(dimension, k -> new ArrayList<>());
            boolean isSaveRoot = directory.equals(dimensionRoot) && dimension.equals(OVERWORLD);

            Files.walkFileTree(real, EnumSet.noneOf(FileVisitOption.class), 1, new SimpleFileVisitor<Path>() {

                @Override
                public FileVisitResult visitFile(Path path, BasicFileAttributes listed) throws IOException {
                    File child = new File(directory, path.getFileName().toString());
                    try {
                        // A name the platform charset can't decode (e.g. non-ASCII under LANG=C) can't be read back
                        child.toPath();
                    } catch (InvalidPathException undecodable) {
                        LOGGER.warn(
                                "Skipping {} in backup: its name cannot be decoded ({})",
                                path,
                                undecodable.getMessage());
                        return FileVisitResult.CONTINUE;
                    }
                    // Windows junctions may be reported as other reparse points rather than symbolic links.
                    boolean link = listed.isSymbolicLink() || listed.isOther();
                    BasicFileAttributes attributes = listed;
                    if (link) {
                        try {
                            attributes = Files.readAttributes(path, BasicFileAttributes.class);
                        } catch (IOException broken) {
                            return FileVisitResult.CONTINUE;
                        }
                    }

                    if (attributes.isDirectory()) {
                        try {
                            // The walk starts from the real path, so only a link's target needs resolving
                            Path childReal = link ? path.toRealPath() : path;
                            if (isSaveRoot && FileUtils.isDimensionFolder(child)) {
                                scan(child, childReal, child, child.getName());
                            } else {
                                scanOrDefer(child, childReal, dimensionRoot, dimension);
                            }
                        } catch (NoSuchFileException gone) {
                            // Removed since it was listed. Something missing further down must still fail the scan.
                            if (Files.exists(path)) throw gone;
                        }
                    } else if (attributes.isRegularFile()) {
                        if (SaveGatedFiles.isSaveTemporary(child.getName())) return FileVisitResult.CONTINUE;
                        // Only a link can leave this directory, which is already known to be outside backup storage.
                        if (link && FileUtils.isInsideAny(path.toRealPath(), storage)) return FileVisitResult.CONTINUE;
                        WorldFile file = WorldFile
                                .from(dimension, dimensionRoot, relativeToWorld ? scanRoot : dimensionRoot, child);
                        file.listedModified = attributes.lastModifiedTime().toMillis();
                        file.worldRelative = relativeToWorld;
                        if (known.add(child.toPath().toAbsolutePath().normalize())) {
                            files.add(file);
                            if (link) links.add(child);
                            if (found != null) found.add(file);
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path path, IOException failure) throws IOException {
                    if (path.equals(real)) {
                        // Left as is, so the parent directory's scan can tell this directory was removed
                        if (failure instanceof NoSuchFileException) throw failure;
                        throw new IOException("Cannot list backup directory: " + directory, failure);
                    }
                    // Removed since it was listed
                    if (failure instanceof NoSuchFileException) return FileVisitResult.CONTINUE;
                    throw failure;
                }
            });
        } finally {
            ancestors.remove(real);
        }
    }

    private void scanOrDefer(File directory, Path real, File dimensionRoot, String dimension) throws IOException {
        if (deferral != null && found == null
                && deferral.test(dimension, relativize(dimensionRoot, directory))
                && real.equals(realRoot.resolve(scanRoot.toPath().relativize(directory.toPath())))) {
            deferred.add(new Deferred(directory, real, dimensionRoot, dimension, new ArrayList<>(ancestors)));
        } else {
            scan(directory, real, dimensionRoot, dimension);
        }
    }

    private static String relativize(File root, File location) {
        return root.toPath().relativize(location.toPath()).toString().replace('\\', '/');
    }

    @RequiredArgsConstructor
    private static final class Deferred {

        final File directory;
        final Path real;
        final File dimensionRoot;
        final String dimension;
        final List<Path> ancestors;
    }
}
