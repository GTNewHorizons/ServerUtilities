package serverutils.task.backup;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.NoSuchFileException;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;

import javax.annotation.Nullable;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.gtnewhorizon.gtnhlib.eventbus.EventBusSubscriber;

import cpw.mods.fml.common.eventhandler.EventPriority;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.PlayerEvent;
import serverutils.lib.util.FileUtils;

/**
 * Keeps player files out of the server-thread snapshot. Player saves aren't held back by suspended world saving, so
 * every save hooks in here first, and the player's files are copied into the spool before they are written. The worker
 * copies the rest when it gets to them. Either way each copy is from before any write during the backup.
 * <p>
 * Files are found by the player's UUID and name, since mods name their files after either. Besides playerdata and
 * stats, this covers the per-player files NEI and Logistics Pipes keep in the world folder: thousands of small files on
 * big servers.
 */
@EventBusSubscriber
public final class PlayerFileGuard {

    private static final Logger LOGGER = LogManager.getLogger();

    @Nullable
    private static volatile PlayerFileGuard active;

    /** Files by their name up to the first dot, lower case. */
    private final Map<String, List<WorldFile>> byKey = new HashMap<>();
    private final Map<WorldFile, Slot> slots = new IdentityHashMap<>();

    private final Object appendLock = new Object();
    private final FileChannel channel;
    private final OutputStream output;
    /** Reads run on the server thread and the backup worker at once, so each has its own buffer. */
    private final ThreadLocal<byte[]> readBuffer = ThreadLocal.withInitial(() -> new byte[16 * 1024]);
    private volatile boolean closed;
    private final boolean logWrites;
    private final AtomicInteger copiedBeforeWrite = new AtomicInteger();

    PlayerFileGuard(File spool, Collection<WorldFile> files) throws IOException {
        this(spool, files, false);
    }

    /** With {@code logWrites}, logs where each write the guard copied files for came from. */
    PlayerFileGuard(File spool, Collection<WorldFile> files, boolean logWrites) throws IOException {
        this.logWrites = logWrites;
        for (WorldFile file : files) {
            byKey.computeIfAbsent(key(file.name()), k -> new ArrayList<>()).add(file);
            slots.put(file, new Slot());
        }
        channel = FileChannel.open(spool.toPath(), StandardOpenOption.WRITE);
        channel.position(channel.size());
        output = new BufferedOutputStream(Channels.newOutputStream(channel), 64 * 1024);
    }

    /**
     * Whether the file belongs to a player: directly in the world's playerdata or stats folder, or a player's NEI or
     * Logistics Pipes file.
     */
    static boolean isPlayerFile(WorldFile file) {
        if (!BackupCandidates.OVERWORLD.equals(file.dimension)) return false;
        String path = file.relativePath();
        int slash = path.lastIndexOf('/');
        if (slash < 0) return false;
        String name = path.substring(slash + 1);
        switch (path.substring(0, slash)) {
            case "playerdata":
            case "stats":
                return true;
            case "NEI/players":
                return name.endsWith(".dat");
            case "logisticspipes":
            case "logisticspipes/names":
                return name.endsWith(".info");
            default:
                return false;
        }
    }

    /** Called before anything writes a player's files. {@code id} may be null when only the name is known. */
    public static void onPlayerSave(@Nullable UUID id, String name) {
        PlayerFileGuard guard = active;
        if (guard != null) guard.stagePlayer(id, name);
    }

    // Mods write player files on logout before the logout save (CosmeticArmorReworked, NEI, Logistics Pipes)
    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onPlayerLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
        onPlayerSave(event.player.getUniqueID(), event.player.getCommandSenderName());
    }

    // Logistics Pipes deletes a player's old name-keyed file on login
    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent event) {
        onPlayerSave(event.player.getUniqueID(), event.player.getCommandSenderName());
    }

    static void activate(PlayerFileGuard guard) {
        active = guard;
    }

    int size() {
        return slots.size();
    }

    void stagePlayer(@Nullable UUID id, String name) {
        int copied = 0;
        for (String key : new String[] { id == null ? null : id.toString(), name }) {
            if (key == null) continue;
            for (WorldFile file : byKey.getOrDefault(key(key), Collections.emptyList())) {
                if (stage(file, slots.get(file))) copied++;
            }
        }
        if (copied == 0) return;
        copiedBeforeWrite.addAndGet(copied);
        if (logWrites) {
            LOGGER.info(
                    "Copied {} files of player {} for the backup before a write",
                    copied,
                    name,
                    new Throwable("Write from"));
        }
    }

    /** How many files the hooks copied right before something wrote them. */
    int copiedBeforeWrite() {
        return copiedBeforeWrite.get();
    }

    /**
     * Where the file's bytes from before any player save during the backup sit in the spool, copying them first if
     * needed, or null if this guard doesn't cover the file. Throws {@link NoSuchFileException} if the file was deleted
     * before it could be copied and isn't back.
     */
    @Nullable
    BackupRoutine.SpoolEntry entry(WorldFile file) throws IOException {
        Slot slot = slots.get(file);
        if (slot == null) return null;
        synchronized (slot) {
            stage(file, slot);
            if (slot.failure instanceof NoSuchFileException deleted) throw deleted;
            if (slot.failure != null) {
                throw new IOException("Could not copy " + file.backing() + " before it was saved", slot.failure);
            }
            return slot.entry;
        }
    }

    /** Copies the file unless that was done or failed for good already. Returns whether this call copied it. */
    private boolean stage(WorldFile file, Slot slot) {
        synchronized (slot) {
            if (slot.entry != null) return false;
            // A file found missing may be back, if a mod replaced it with a delete and a rename
            if (slot.failure != null && !(slot.failure instanceof NoSuchFileException && file.backing().exists())) {
                return false;
            }
            slot.failure = null;
            try {
                slot.entry = append(file);
                return true;
            } catch (NoSuchFileException e) {
                // Reported with the backup's other deleted files
                slot.failure = e;
            } catch (IOException | RuntimeException e) {
                // A save racing the end of the backup needs no copy
                if (!closed) LOGGER.warn("Could not copy {} for the backup before it was saved", file.backing(), e);
                slot.failure = e;
            }
            return false;
        }
    }

    /**
     * Copies the file into the spool. Called holding the file's slot, which keeps the hooks from letting it be saved
     * meanwhile, so it is read without the spool's lock: a slow read must not hold up the saves of other players.
     */
    private BackupRoutine.SpoolEntry append(WorldFile file) throws IOException {
        if (closed) throw new IOException("The backup has ended");
        ZipEntry captured = new ZipEntry(FileUtils.getRelativePath(file.backing()));
        Copy copy = new Copy();
        BackupRoutine.captureFile(file, captured, copy, readBuffer.get());
        // A copy rejected for a change during the read sits in front of the accepted one
        int size = (int) captured.getSize();
        synchronized (appendLock) {
            if (closed) throw new IOException("The backup has ended");
            output.write(copy.bytes(), copy.size() - size, size);
            output.flush();
            return new BackupRoutine.SpoolEntry(captured, channel.position() - size);
        }
    }

    private static final class Copy extends ByteArrayOutputStream {

        byte[] bytes() {
            return buf;
        }
    }

    /** Stops the hooks and closes the spool; an append in progress finishes first. */
    void close() throws IOException {
        if (active == this) active = null;
        synchronized (appendLock) {
            if (closed) return;
            closed = true;
            try {
                output.close();
            } finally {
                channel.close();
            }
        }
    }

    private static String key(String name) {
        int dot = name.indexOf('.');
        return (dot < 0 ? name : name.substring(0, dot)).toLowerCase(Locale.ROOT);
    }

    private static final class Slot {

        BackupRoutine.SpoolEntry entry;
        Exception failure;
    }
}
