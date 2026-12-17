package java.awt;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Stands in for the desktop integration, which a headless Android runtime does not have. Links are
 * handed to the app through a file named by -Dnecesse.openurl, and the app opens them.
 */
public class Desktop {
    public enum Action { OPEN, EDIT, PRINT, MAIL, BROWSE }

    private static final Desktop INSTANCE = new Desktop();

    private Desktop() {
    }

    public static boolean isDesktopSupported() {
        return System.getProperty("necesse.openurl") != null;
    }

    public static Desktop getDesktop() {
        if (!isDesktopSupported()) throw new UnsupportedOperationException("no desktop");
        return INSTANCE;
    }

    public boolean isSupported(Action action) {
        return action == Action.BROWSE;
    }

    public void browse(URI uri) throws IOException {
        Path file = Path.of(System.getProperty("necesse.openurl"));
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(temporary, uri.toString().getBytes(StandardCharsets.UTF_8));
        Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /* Folders and files have no viewer on the phone. */
    public void open(File file) throws IOException {
        throw new UnsupportedOperationException("cannot open files");
    }
}
