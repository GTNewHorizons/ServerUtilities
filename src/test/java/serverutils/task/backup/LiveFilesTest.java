package serverutils.task.backup;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;

import org.junit.Test;

public class LiveFilesTest {

    private final File worldDir = new File("build/live-files-test/world").getAbsoluteFile();
    private final Path world = worldDir.toPath().normalize();
    private final LiveFiles live = new LiveFiles(
            Arrays.asList("tempora/**", "**/DistantHorizons.sqlite*", " opencomputers/*/** ", "./exact.dat", ""));

    @Test
    public void contains_MatchesPathsBelowTheWorld() {
        assertTrue(live.contains(file(BackupCandidates.OVERWORLD, "tempora/databases/blocks.db"), world));
        assertTrue(live.contains(file(BackupCandidates.OVERWORLD, "data/DistantHorizons.sqlite"), world));
        assertTrue(live.contains(file("DIM-1", "DIM-1/data/DistantHorizons.sqlite-wal"), world));
        assertTrue(live.contains(file(BackupCandidates.OVERWORLD, "opencomputers/abc/init.lua"), world));
        assertTrue(live.contains(file(BackupCandidates.OVERWORLD, "exact.dat"), world));

        assertFalse(live.contains(file(BackupCandidates.OVERWORLD, "opencomputers/state.dat"), world));
        assertFalse(live.contains(file(BackupCandidates.OVERWORLD, "DIM7/tempora/blocks.db"), world));
        assertFalse(live.contains(file(BackupCandidates.OVERWORLD, "data/exact.dat"), world));
        assertFalse(live.contains(file("DIM7", "DIM7/region/r.0.0.mca"), world));
        WorldFile outside = new WorldFile(
                "tempora/a.db",
                new File(worldDir.getParentFile(), "tempora/a.db"),
                WorldFile.Kind.MISC);
        assertFalse(live.contains(outside, world));
    }

    @Test
    public void containsFolder_OnlyForFoldersWhoseWholeContentsAreLive() {
        assertTrue(live.containsFolder(BackupCandidates.OVERWORLD, "tempora"));
        assertTrue(live.containsFolder(BackupCandidates.OVERWORLD, "opencomputers/abc"));
        assertFalse(live.containsFolder(BackupCandidates.OVERWORLD, "opencomputers"));
        assertFalse(live.containsFolder(BackupCandidates.OVERWORLD, "data"));
        assertFalse(live.containsFolder("DIM7", "tempora"));
        assertTrue(new LiveFiles(Collections.singletonList("DIM7/tempora/**")).containsFolder("DIM7", "tempora"));
        assertTrue(LiveFiles.NONE.isEmpty());
    }

    private WorldFile file(String dimension, String path) {
        return new WorldFile(dimension, path, new File(worldDir, path), WorldFile.Kind.MISC);
    }
}
