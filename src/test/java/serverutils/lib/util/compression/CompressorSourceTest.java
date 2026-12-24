package serverutils.lib.util.compression;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.Random;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.apache.commons.io.IOUtils;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import serverutils.ServerUtilitiesConfig;

public class CompressorSourceTest {

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void bothCompressorsLetModsDeleteTheFileTheyAreReading() throws Exception {
        byte[] data = new byte[256 * 1024];
        new Random(0).nextBytes(data);
        for (boolean legacy : new boolean[] { false, true }) {
            File source = temporary.newFile();
            Files.write(source.toPath(), data);
            boolean[] deleted = new boolean[1];
            ByteArrayOutputStream sink = new ByteArrayOutputStream() {

                private boolean tried;

                @Override
                public synchronized void write(byte[] bytes, int offset, int length) {
                    super.write(bytes, offset, length);
                    // The file is open by now: the entry starts after it is
                    if (!tried) {
                        tried = true;
                        deleted[0] = source.delete();
                    }
                }
            };
            ICompress compressor = legacy ? new LegacyCompressor() : new CommonsCompressor();
            OutputStream output = legacy ? new ZipOutputStream(sink) : new ZipArchiveOutputStream(sink);
            Field field = compressor.getClass().getDeclaredField("output");
            field.setAccessible(true);
            field.set(compressor, output);
            try {
                compressor.addFileToArchive(source, "data");
            } finally {
                compressor.close();
            }

            String label = legacy ? "legacy" : "commons";
            assertTrue(label + ": deleting the file being read", deleted[0]);
            try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(sink.toByteArray()))) {
                assertEquals(label, "data", zip.getNextEntry().getName());
                assertArrayEquals(label, data, IOUtils.toByteArray(zip));
            }
        }
    }

    @Test
    public void legacyCompressorAtLevelZero_DeflatesWithoutCompressing() throws Exception {
        // STORED would need the size and CRC before the copy: a second read that a changing file fails
        byte[] data = new byte[64 * 1024];
        new Random(0).nextBytes(data);
        File source = temporary.newFile();
        Files.write(source.toPath(), data);
        File archive = new File(temporary.getRoot(), "level0.zip");

        int previousLevel = ServerUtilitiesConfig.backups.compression_level;
        ServerUtilitiesConfig.backups.compression_level = 0;
        try (ICompress compressor = new LegacyCompressor()) {
            compressor.createOutputStream(archive);
            compressor.addFileToArchive(source, "data");
        } finally {
            ServerUtilitiesConfig.backups.compression_level = previousLevel;
        }

        try (ZipFile zip = new ZipFile(archive)) {
            ZipEntry entry = zip.getEntry("data");
            assertEquals(ZipEntry.DEFLATED, entry.getMethod());
            assertTrue("level 0 keeps the data uncompressed", entry.getCompressedSize() >= data.length);
            try (InputStream input = zip.getInputStream(entry)) {
                assertArrayEquals(data, IOUtils.toByteArray(input));
            }
        }
    }
}
