package serverutils.lib.util.compression;

import static serverutils.ServerUtilitiesConfig.backups;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.zip.ZipEntry;

import javax.annotation.Nullable;

import net.minecraftforge.common.DimensionManager;

import org.apache.commons.compress.archivers.ArchiveEntry;
import org.apache.commons.compress.archivers.ArchiveOutputStream;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;

public class CommonsCompressor implements ICompress {

    private ArchiveOutputStream output;

    @Override
    public void createOutputStream(File file) throws IOException {
        ZipArchiveOutputStream zaos = new ZipArchiveOutputStream(file) {

            @Override
            public void close() throws IOException {
                try {
                    super.close();
                } catch (IOException | RuntimeException | Error failure) {
                    // Commons Compress 1.8 skips closing the file when finish() rejects an incomplete entry.
                    finished = true;
                    try {
                        super.close();
                    } catch (IOException cleanup) {
                        failure.addSuppressed(cleanup);
                    }
                    throw failure;
                } finally {
                    def.end();
                }
            }
        };
        if (backups.compression_level == 0) {
            zaos.setMethod(ZipEntry.STORED);
        } else {
            zaos.setLevel(backups.compression_level);
        }

        File worldDir = DimensionManager.getCurrentSaveRootDirectory();
        if (worldDir != null) {
            zaos.setComment(worldDir.getName());
        }

        output = zaos;
    }

    @Override
    public void addFileToArchive(File file, String name) throws IOException {
        // Opened before the entry starts, so a missing file leaves the archive untouched
        try (InputStream input = ICompress.openForReading(file)) {
            ArchiveEntry entry = output.createArchiveEntry(file, name);
            output.putArchiveEntry(entry);
            ICompress.copyInterruptibly(input, output);
        }
        output.closeArchiveEntry();
    }

    @Override
    public void addStreamToArchive(InputStream input, ZipEntry entry) throws IOException {
        // Older Commons Compress rejects a ZipEntry whose compression method is still unset.
        ZipArchiveEntry captured = new ZipArchiveEntry(entry.getName());
        captured.setSize(entry.getSize());
        captured.setTime(entry.getTime());
        captured.setCrc(entry.getCrc());
        output.putArchiveEntry(captured);
        ICompress.copyEntry(input, output, entry);
        output.closeArchiveEntry();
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
        // uses native zip file implementation because reading the
        // comment from a commons compress ZipFile is significantly slower
        try (java.util.zip.ZipFile zipFile = new java.util.zip.ZipFile(file)) {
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
