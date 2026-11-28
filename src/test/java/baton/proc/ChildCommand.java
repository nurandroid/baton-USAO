package baton.proc;

import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Команда запуска {@link TestChild} тем же JDK. */
public final class ChildCommand {

    private ChildCommand() {
    }

    public static String java() {
        return Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java").toString();
    }

    public static List<String> args(String... modeArgs) {
        try {
            List<String> a = new ArrayList<>(List.of("-cp",
                    Path.of(TestChild.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString(),
                    TestChild.class.getName()));
            a.addAll(List.of(modeArgs));
            return a;
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }
}
