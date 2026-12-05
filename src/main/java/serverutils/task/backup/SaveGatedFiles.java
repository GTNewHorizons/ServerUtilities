package serverutils.task.backup;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import javax.annotation.Nullable;

/**
 * World files that only change on world saves, or that a mod may rewrite at any time without harm. While a backup has
 * world saving suspended the worker can read them live, so the server thread does not copy them. These rules only look
 * at paths; the caller rules out links to somewhere else.
 */
final class SaveGatedFiles {

    /**
     * Folders at the world root that only hold save-gated data, so the server thread doesn't even list them.
     * <ul>
     * <li>BetterQuesting writes on the overworld save event. Only admin commands write at other times.</li>
     * <li>GTNHLib teams, EnderStorage, Backpacks and AE2 meteor spawn data are written on world save or shutdown. A
     * backup cancelled at shutdown never publishes its archive.</li>
     * <li>BuildCraft rewrites its zone maps from its own thread at any time, but they are a cache it rebuilds.</li>
     * <li>Tempora writes its SQLite databases all the time. A file copy can't capture them consistently, snapshot or
     * not, so they are read live and the backup says so.</li>
     * </ul>
     */
    private static final Set<String> ROOT_FOLDERS = new HashSet<>(
            Arrays.asList(
                    "betterquesting",
                    "gtnhteams",
                    "EnderStorage",
                    "backpacks",
                    "AE2/spawndata",
                    "buildcraft/zonemap",
                    "tempora"));

    /** Vanilla and Forge write these on world save only. ForgeMultipart discards what it reads back from its file. */
    private static final Set<String> DIMENSION_FILES = new HashSet<>(
            Arrays.asList("level.dat", "level.dat_old", "forcedchunks.dat", "multipart.dat"));

    private static final Set<String> WIRELESS_ETHER = new HashSet<>(
            Arrays.asList("fmap.dat", "node1.dat", "node2.dat", "dimMap.dat"));

    private static final Set<String> COFH_REGISTRIES = new HashSet<>(
            Arrays.asList("EnderFrequencies.cfg", "EnderDestinations.cfg"));

    private SaveGatedFiles() {}

    /**
     * Whether the server-thread scan can leave a directory to the worker. {@code local} is its path below the dimension
     * root, with / separators. Region files are only written by world saves, GregTech chunk data on the save event.
     */
    static boolean isDeferredDirectory(String dimension, String local) {
        if (local.equals("region") || local.equals("gregtech")) return true;
        // Thermos keeps a dimension's GT data one folder deeper, in a folder named after the dimension
        if (local.equals(dimension + "/gregtech")) return true;
        return BackupCandidates.OVERWORLD.equals(dimension) && ROOT_FOLDERS.contains(local);
    }

    /** Whether a file the server thread listed is only written by world saves. */
    static boolean isSaveGated(WorldFile file, Path world) {
        String[] relative = relativePath(file, world);
        if (relative == null) return false;
        String name = file.name();

        // These exist once per dimension folder, so match below the file's own dimension root.
        String[] local = relative;
        if (relative.length > 1 && relative[0].equals(file.dimension)) {
            local = Arrays.copyOfRange(relative, 1, relative.length);
        }
        boolean worldRoot = local.length == relative.length;

        if (local.length == 1) {
            // Thaumic Horizons writes its pocket plane data on the overworld save event
            return DIMENSION_FILES.contains(name) || (worldRoot && name.equals("pocketplane.dat"));
        }
        if (local.length != 2) return false;
        switch (local[0]) {
            case "data":
                // MapStorage writes these on world saves. SU holds back mods that save them directly during a backup.
                // Vanilla rewrites idcounts.dat on demand, Hodgepodge rewrites or deletes TG-SaveData.dat on login.
                return name.endsWith(".dat") && !name.equals("idcounts.dat") && !name.equals("TG-SaveData.dat");
            case "RedstoneEther":
                // Wireless Redstone writes these on the world save event; its property files can change at any time.
                return WIRELESS_ETHER.contains(name);
            case "cofh":
                return worldRoot && COFH_REGISTRIES.contains(name);
            default:
                return false;
        }
    }

    /** Whether a world file read live may change during the backup without that being a problem worth reporting. */
    static boolean mayChange(WorldFile file, Path world) {
        String[] relative = relativePath(file, world);
        if (relative == null || relative.length < 2) return false;
        return relative[0].equals("tempora")
                || (relative.length > 2 && relative[0].equals("buildcraft") && relative[1].equals("zonemap"));
    }

    static boolean isTempora(WorldFile file, Path world) {
        String[] relative = relativePath(file, world);
        return relative != null && relative.length > 1 && relative[0].equals("tempora");
    }

    /** The file's path below the world folder, or null if it is somewhere else. */
    @Nullable
    private static String[] relativePath(WorldFile file, Path world) {
        Path path = file.backing().toPath().toAbsolutePath().normalize();
        if (!path.startsWith(world)) return null;
        Path relative = world.relativize(path);
        String[] parts = new String[relative.getNameCount()];
        for (int i = 0; i < parts.length; i++) parts[i] = relative.getName(i).toString();
        return parts;
    }
}
