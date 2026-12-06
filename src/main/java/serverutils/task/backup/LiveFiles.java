package serverutils.task.backup;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Predicate;

import serverutils.lib.util.FileUtils;

/**
 * The world files listed in live_backup_files: read while the archive is written, never copied up front. Patterns are
 * relative to the world folder.
 */
final class LiveFiles {

    static final LiveFiles NONE = new LiveFiles(new ArrayList<>());

    private final List<Predicate<Path>> files = new ArrayList<>();
    /** Folders whose whole contents are live, from patterns ending in /**. */
    private final List<Predicate<Path>> folders = new ArrayList<>();

    LiveFiles(Collection<String> patterns) {
        for (String pattern : patterns) {
            pattern = FileUtils.normalizeBackupPattern(pattern.trim());
            if (pattern.isEmpty()) continue;
            files.add(FileUtils.exactBackupMatcher(pattern));
            if (pattern.endsWith("/**")) {
                folders.add(FileUtils.exactBackupMatcher(pattern.substring(0, pattern.length() - 3)));
            }
        }
    }

    boolean isEmpty() {
        return files.isEmpty();
    }

    boolean contains(WorldFile file, Path world) {
        if (files.isEmpty() || file.isRegionFile()) return false;
        Path relative;
        String known = file.worldPath();
        if (known != null) {
            relative = Paths.get(known);
        } else {
            Path path = file.backing().toPath().toAbsolutePath().normalize();
            if (!path.startsWith(world)) return false;
            relative = world.relativize(path);
        }
        for (Predicate<Path> matcher : files) {
            if (matcher.test(relative)) return true;
        }
        return false;
    }

    /** Whether everything in the folder is live. {@code local} is its path below the dimension root. */
    boolean containsFolder(String dimension, String local) {
        if (folders.isEmpty()) return false;
        Path relative = Paths.get(BackupCandidates.OVERWORLD.equals(dimension) ? local : dimension + "/" + local);
        for (Predicate<Path> matcher : folders) {
            if (matcher.test(relative)) return true;
        }
        return false;
    }
}
