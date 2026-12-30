package serverutils.task.backup;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.annotation.Nullable;

import serverutils.lib.util.FileUtils;

public final class WorldFile {

    private static final String PALETTIZED_EXTENSION = ".palettized";
    // Matches region/r.<x>.<z>.mca, region/r.<x>.<z>.palettized and region/z.<x>.<y>.<z>.palettized
    private static final Pattern REGION_PATH = Pattern.compile(
            "region/(?:r\\.(-?\\d+\\.-?\\d+)\\.(?:mca|palettized)|z\\.(-?\\d+)\\.-?\\d+\\.(-?\\d+)\\.palettized)");
    private final String relativePath;
    private final File backing;
    private final Kind kind;
    @Nullable
    public final String dimension;

    long listedModified = -1;
    /** The modification time of the version the backup copied up front, read as {@link #currentMtime()} reads it. */
    long copiedModified = -1;
    /** Set when {@link #relativePath} is relative to the world folder, as a world-relative scan lists it. */
    boolean worldRelative;

    public WorldFile(@Nullable String dimension, String relativePath, File backing, Kind kind) {
        this.dimension = dimension;
        this.relativePath = relativePath;
        this.backing = backing;
        this.kind = kind;
    }

    public WorldFile(String relativePath, File backing, Kind kind) {
        this(null, relativePath, backing, kind);
    }

    /**
     * Classifies a file by its path relative to its dimension root. Only a file that matches {@link #REGION_PATH}
     * directly under the dimension root is region data; anything else (including stray or nested .mca files) is misc.
     */
    public static WorldFile from(String dimension, File dimensionRoot, File location) {
        return from(dimension, dimensionRoot, dimensionRoot, location);
    }

    public static WorldFile from(String dimension, File dimensionRoot, File nameRoot, File location) {
        Kind kind = REGION_PATH.matcher(relativize(dimensionRoot, location)).matches() ? Kind.REGION : Kind.MISC;
        return new WorldFile(dimension, relativize(nameRoot, location), location, kind);
    }

    public static WorldFile from(String dimension, File root, String path) {
        return from(dimension, root, root, new File(root, path));
    }

    private static String relativize(File root, File location) {
        // A listed file's path starts with its root's, which spares the far slower Path.relativize
        String rootPath = root.getPath();
        String path = location.getPath();
        int start = rootPath.endsWith(File.separator) ? rootPath.length() : rootPath.length() + 1;
        if (path.length() > start && path.startsWith(rootPath) && path.charAt(start - 1) == File.separatorChar) {
            return path.substring(start).replace('\\', '/');
        }
        return root.toPath().relativize(location.toPath()).toString().replace('\\', '/');
    }

    public String name() {
        return backing.getName();
    }

    /** The path below the world folder with / separators, or null when it isn't known without a lookup. */
    @Nullable
    String worldPath() {
        return worldRelative ? relativePath : null;
    }

    public boolean isRegionFile() {
        return kind == Kind.REGION;
    }

    public boolean isPalettized() {
        return name().endsWith(PALETTIZED_EXTENSION);
    }

    /** Returns r.0.-1 for r.0.-1.mca, and also for z.0.3.-1.palettized. */
    String regionName() {
        Matcher path = REGION_PATH.matcher("region/" + name());
        if (!path.matches()) throw new IllegalStateException("Not a region file: " + this);
        return "r." + (path.group(1) != null ? path.group(1) : path.group(2) + "." + path.group(3));
    }

    /** The modification time the directory listing reported, when one was kept, so no extra lookup is needed. */
    public long mtime() {
        return listedModified >= 0 ? listedModified : backing.lastModified();
    }

    /** Whether {@link #mtime()} comes from the directory listing rather than a lookup of its own. */
    public boolean isListed() {
        return listedModified >= 0;
    }

    /** The modification time as it is now, read the same way as {@link #mtime()} so the two can be compared. */
    public long currentMtime() throws IOException {
        // On Java 8, File.lastModified() can drop the milliseconds the listing keeps.
        return isListed() ? Files.getLastModifiedTime(backing.toPath()).toMillis() : backing.lastModified();
    }

    /** Whether the file was modified after the listing saw it. False when no listing time was kept. */
    public boolean changedSinceListed() throws IOException {
        return isListed() && currentMtime() != listedModified;
    }

    public long size() {
        return backing.length();
    }

    public String relativePath() {
        return relativePath;
    }

    public File backing() {
        return backing;
    }

    public Kind kind() {
        return kind;
    }

    public String runtimeRelativePath() {
        return FileUtils.getRelativePath(backing);
    }

    @Override
    public boolean equals(Object obj) {
        if (obj == this) return true;
        if (obj == null || obj.getClass() != this.getClass()) return false;
        var that = (WorldFile) obj;
        return Objects.equals(this.relativePath, that.relativePath) && Objects.equals(this.backing, that.backing)
                && Objects.equals(this.kind, that.kind);
    }

    @Override
    public int hashCode() {
        return Objects.hash(relativePath, backing, kind);
    }

    @Override
    public String toString() {
        return "WorldFile[" + "relativePath="
                + relativePath
                + ", "
                + "backing="
                + backing
                + ", "
                + "kind="
                + kind
                + ']';
    }

    public enum Kind {
        REGION,
        MISC
    }
}
