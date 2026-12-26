package serverutils.lib.util.compression;

import static serverutils.ServerUtilitiesConfig.backups;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import javax.annotation.Nullable;

import net.minecraftforge.common.DimensionManager;

public class LegacyCompressor implements ICompress {

    private ZipOutputStream output;

    @Override
    public void createOutputStream(File file) throws IOException {
        output = new ZipOutputStream(new FileOutputStream(file));
        // Level 0 deflates rather than STORED: java.util.zip needs a STORED file's size and CRC up front, and a file
        // that changes between that read and the copy fails the whole archive
        output.setLevel(backups.compression_level);

        File worldDir = DimensionManager.getCurrentSaveRootDirectory();
        if (worldDir != null) {
            output.setComment(worldDir.getName());
        }
    }

    @Override
    public void addFileToArchive(File file, String name) throws IOException {
        // Opened before the entry starts, so a missing file leaves the archive untouched
        try (InputStream input = ICompress.openForReading(file)) {
            output.putNextEntry(new ZipEntry(name));
            ICompress.copyInterruptibly(input, output);
        }
        output.closeEntry();
    }

    @Override
    public void addStreamToArchive(InputStream input, ZipEntry entry) throws IOException {
        output.putNextEntry(new ZipEntry(entry));
        ICompress.copyEntry(input, output, entry);
        output.closeEntry();
    }

    @Override
    public boolean isOldBackup(File archive) throws IOException {
        return ArchiveExtraction.isOldBackup(archive);
    }

    @Override
    public void extractArchive(File archive, boolean includeGlobal, boolean isOldBackup, File preserved, File recovery)
            throws IOException {
        ArchiveExtraction.extract(archive, includeGlobal, isOldBackup, preserved, recovery);
    }

    @Override
    public @Nullable String getWorldName(File file) throws IOException {
        if (file.isDirectory() || !file.getName().endsWith(".zip")) return null;
        try (ZipFile zipFile = new ZipFile(file)) {
            return zipFile.getComment();
        }
    }

    @Override
    public void close() throws Exception {
        if (output != null) {
            output.close();
        }
    }
}
