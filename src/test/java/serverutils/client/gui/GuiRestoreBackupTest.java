package serverutils.client.gui;

import static org.junit.Assert.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import serverutils.ServerUtilitiesConfig;
import serverutils.lib.util.FileUtils;
import serverutils.lib.util.compression.ICompress;
import serverutils.task.backup.BackupRoutine;

public class GuiRestoreBackupTest {

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder(new File("build"));

    @BeforeClass
    public static void configureBackups() {
        ServerUtilitiesConfig.backups.backup_folder_path = "build/test-backups";
    }

    @Test
    public void preparationProtectsArchivesAndRecoveryFiles() throws Exception {
        Files.createDirectories(BackupRoutine.getDefaultBackupFolder().toPath());
        Files.createDirectories(BackupRoutine.BACKUP_TEMP_FOLDER.toPath());
        File otherBackup = Files
                .createTempFile(BackupRoutine.getDefaultBackupFolder().toPath(), "restore-test-", ".zip").toFile();
        File staged = Files.createTempFile(BackupRoutine.BACKUP_TEMP_FOLDER.toPath(), "restore-test-", ".tmp").toFile();
        String[] previousPatterns = ServerUtilitiesConfig.backups.additional_backup_files;
        try {
            for (boolean wildcard : new boolean[] { false, true }) {
                File root = temporary.newFolder();
                File previousRoot = new File(root, "recovery");
                File additionalRecovery = new File(previousRoot, "additional");
                File previousWorld = new File(root, "previous-world");
                File recoveryFile = write(new File(additionalRecovery, "existing.dat"), "recovery");
                File stagedRestore = write(new File(previousRoot, ".su-restore-test/new/value"), "staged");
                File oldWorldFile = write(new File(previousWorld, "level.dat"), "old-world");
                File global = write(new File(root, "settings.dat"), "settings");
                File archive = new File(root, "selected.zip");
                File restored = new File(root, "restored.dat");
                archive(archive, "world", FileUtils.getRelativePath(restored));
                byte[] originalArchive = Files.readAllBytes(archive.toPath());
                String suffix = wildcard ? "/**" : "";
                ServerUtilitiesConfig.backups.additional_backup_files = new String[] {
                        FileUtils.getRelativePath(root) + suffix,
                        FileUtils.getRelativePath(BackupRoutine.getDefaultBackupFolder()) + suffix,
                        FileUtils.getRelativePath(BackupRoutine.BACKUP_TEMP_FOLDER) + suffix };
                Map<File, File> moved = new LinkedHashMap<>();
                Method prepare = GuiRestoreBackup.class.getDeclaredMethod(
                        "renameAdditionalFiles",
                        File.class,
                        boolean.class,
                        Map.class,
                        File.class,
                        File.class);
                prepare.setAccessible(true);
                prepare.invoke(gui("world"), additionalRecovery, true, moved, archive, previousWorld);
                assertEquals(1, moved.size());
                assertTrue(moved.get(global).isFile());
                assertTrue(moved.get(global).toPath().startsWith(additionalRecovery.toPath()));
                assertFalse(global.exists());
                assertArrayEquals(originalArchive, Files.readAllBytes(archive.toPath()));
                assertTrue(otherBackup.isFile());
                assertTrue(staged.isFile());
                assertTrue(recoveryFile.isFile());
                assertTrue(stagedRestore.isFile());
                assertTrue(oldWorldFile.isFile());
                try (ICompress compressor = ICompress.createCompressor()) {
                    compressor.extractArchive(archive, true, false, null, null);
                }
                assertEquals("restored", new String(Files.readAllBytes(restored.toPath()), StandardCharsets.UTF_8));
            }
        } finally {
            ServerUtilitiesConfig.backups.additional_backup_files = previousPatterns;
            Files.deleteIfExists(otherBackup.toPath());
            Files.deleteIfExists(staged.toPath());
        }
    }

    @Test
    public void archiveInsideWorldRemainsReadableAfterWorldIsMoved() throws Exception {
        File saves = new File("saves");
        Files.createDirectories(saves.toPath());
        File world = Files.createTempDirectory(saves.toPath(), "restore-prep-").toFile();
        File preserved = new File(saves, world.getName() + "_old");
        File recoveryRoot = new File("backups_before_restore");
        Files.createDirectories(recoveryRoot.toPath());
        Set<File> previousRecovery = new HashSet<>(Arrays.asList(recoveryRoot.listFiles()));
        String[] previousPatterns = ServerUtilitiesConfig.backups.additional_backup_files;
        try {
            write(new File(world, "level.dat"), "original");
            File archive = new File(world, "backups/selected.zip");
            archive(archive, world.getName(), "saves/" + world.getName() + "/level.dat");
            ServerUtilitiesConfig.backups.additional_backup_files = new String[] {
                    "saves/" + world.getName() + "/backups/**" };
            GuiRestoreBackup gui = gui(world.getName());
            Method restore = GuiRestoreBackup.class.getDeclaredMethod("loadBackup", File.class, boolean.class);
            restore.setAccessible(true);
            restore.invoke(gui, archive, true);
            verify(gui).closeGui();
            assertEquals(
                    "restored",
                    new String(Files.readAllBytes(new File(world, "level.dat").toPath()), StandardCharsets.UTF_8));
            assertEquals(
                    "original",
                    new String(Files.readAllBytes(new File(preserved, "level.dat").toPath()), StandardCharsets.UTF_8));
            assertTrue(new File(preserved, "backups/selected.zip").isFile());
        } finally {
            ServerUtilitiesConfig.backups.additional_backup_files = previousPatterns;
            FileUtils.delete(world);
            FileUtils.delete(preserved);
            for (File file : recoveryRoot.listFiles()) {
                if (!previousRecovery.contains(file)) FileUtils.delete(file);
            }
        }
    }

    @Test
    public void backupCacheRefreshesWorldGroupingAfterArchiveReplacement() throws Exception {
        Files.createDirectories(BackupRoutine.getDefaultBackupFolder().toPath());
        Path path = Files.createTempFile(BackupRoutine.getDefaultBackupFolder().toPath(), "cache-replaced-", ".zip");
        Path replacement = null;
        try {
            archive(path.toFile(), "world-a", "world-a/level.dat");
            Files.setLastModifiedTime(path, FileTime.fromMillis(1));
            assertTrue(scanBackups().get("world-a").contains(path.toFile()));
            BasicFileAttributes before = Files.readAttributes(path, BasicFileAttributes.class);
            replacement = Files.createTempFile(path.getParent(), "replacement-", ".zip");
            archive(replacement.toFile(), "world-b", "world-b/level.dat");
            if (before.fileKey() != null) Files.setLastModifiedTime(replacement, before.lastModifiedTime());
            Files.move(replacement, path, StandardCopyOption.REPLACE_EXISTING);
            replacement = null;
            assertEquals(before.size(), Files.size(path));
            Map<String, List<File>> worlds = scanBackups();
            assertFalse(worlds.containsKey("world-a"));
            assertTrue(worlds.get("world-b").contains(path.toFile()));
        } finally {
            Files.deleteIfExists(path);
            if (replacement != null) Files.deleteIfExists(replacement);
        }
    }

    @Test
    public void backupCacheRefreshesOnAdditionsAndDeletions() throws Exception {
        Files.createDirectories(BackupRoutine.getDefaultBackupFolder().toPath());
        Path first = Files.createTempFile(BackupRoutine.getDefaultBackupFolder().toPath(), "cache-first-", ".zip");
        Path added = null;
        try {
            archive(first.toFile(), "world-a", "level.dat");
            Files.setLastModifiedTime(first, FileTime.fromMillis(1));
            assertTrue(scanBackups().containsKey("world-a"));
            Object cached = scannedBackup(first);
            assertTrue(scanBackups().containsKey("world-a"));
            assertSame("Unchanged backups must not be read again", cached, scannedBackup(first));

            archive(first.toFile(), "world-longer", "level.dat");
            Files.setLastModifiedTime(first, FileTime.fromMillis(1));
            assertEquals(
                    "Size changed at the same mtime",
                    Collections.singleton("world-longer"),
                    scanBackups().keySet());

            archive(first.toFile(), "world-edited", "level.dat");
            assertEquals(
                    "Mtime changed at the same size",
                    Collections.singleton("world-edited"),
                    scanBackups().keySet());

            Files.delete(first);
            added = Files.createTempFile(BackupRoutine.getDefaultBackupFolder().toPath(), "cache-added-", ".zip");
            archive(added.toFile(), "world-added", "level.dat");
            assertEquals(Collections.singleton("world-added"), scanBackups().keySet());
        } finally {
            Files.deleteIfExists(first);
            if (added != null) Files.deleteIfExists(added);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, List<File>> scanBackups() throws Exception {
        Method scan = GuiRestoreBackup.class.getDeclaredMethod("scanBackups");
        scan.setAccessible(true);
        scan.invoke(null);
        Field worlds = GuiRestoreBackup.class.getDeclaredField("worldBackups");
        worlds.setAccessible(true);
        return (Map<String, List<File>>) worlds.get(null);
    }

    private static Object scannedBackup(Path path) throws Exception {
        Field scanned = GuiRestoreBackup.class.getDeclaredField("scannedBackups");
        scanned.setAccessible(true);
        return ((Map<?, ?>) scanned.get(null)).get(path.toFile());
    }

    private static GuiRestoreBackup gui(String worldName) throws Exception {
        GuiRestoreBackup gui = mock(GuiRestoreBackup.class);
        Field name = GuiRestoreBackup.class.getDeclaredField("worldName");
        name.setAccessible(true);
        name.set(gui, worldName);
        return gui;
    }

    private static File write(File file, String contents) throws Exception {
        Files.createDirectories(file.toPath().getParent());
        Files.write(file.toPath(), contents.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private static void archive(File file, String worldName, String entry) throws Exception {
        Files.createDirectories(file.toPath().getParent());
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(file.toPath()))) {
            zip.setComment(worldName);
            zip.putNextEntry(new ZipEntry(entry));
            zip.write("restored".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
    }
}
