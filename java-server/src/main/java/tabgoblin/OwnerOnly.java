package tabgoblin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

/**
 * Makes a file or a folder of TabGoblin's readable by the user who owns it and nobody else: the
 * pairing token, the agents' keys and the audit log. On Windows the system has no such
 * permissions; a file there inherits the user profile's access list, which is per-user already.
 */
final class OwnerOnly {

    private OwnerOnly() {
    }

    /** The owner may read and write the file; nobody else may do anything with it. */
    static void file(Path file) throws IOException {
        set(file, "rw-------");
    }

    /** The owner may list, read and write in the folder; nobody else may do anything with it. */
    static void folder(Path folder) throws IOException {
        set(folder, "rwx------");
    }

    private static void set(Path path, String permissions) throws IOException {
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions));
        } catch (UnsupportedOperationException e) {
            // Windows: per-user already.
        }
    }
}
