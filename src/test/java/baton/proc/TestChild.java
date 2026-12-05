package baton.proc;

import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/** Дочерний процесс для испытаний запускателя; режим — в первом аргументе. */
public final class TestChild {

    private TestChild() {
    }

    private static String javaCommand() {
        return ProcessHandle.current().info().command().orElseThrow();
    }

    private static String classes() throws Exception {
        return Path.of(TestChild.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    private static void spawnSleeper(PrintStream out) throws Exception {
        Process grandchild = new ProcessBuilder(javaCommand(), "-cp", classes(), TestChild.class.getName(),
                "sleep", "60000").inheritIO().start();
        out.println("grandchild=" + grandchild.pid());
        out.flush();
    }

    public static void main(String[] args) throws Exception {
        PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        PrintStream err = new PrintStream(System.err, true, StandardCharsets.UTF_8);
        switch (args[0]) {
            case "echo" -> {
                String text = new String(System.in.readAllBytes(), StandardCharsets.UTF_8);
                out.println("stdin=" + text);
                err.println("ошибка-вывод");
            }
            case "info" -> {
                out.println("cwd=" + Path.of("").toAbsolutePath());
                out.println("args=" + String.join("|", Arrays.copyOfRange(args, 1, args.length)));
            }
            case "exit" -> {
                out.println("выход");
                System.exit(Integer.parseInt(args[1]));
            }
            case "sleep" -> Thread.sleep(Long.parseLong(args[1]));
            case "spawn" -> {
                String java = ProcessHandle.current().info().command().orElseThrow();
                String classes = Path.of(TestChild.class.getProtectionDomain().getCodeSource()
                        .getLocation().toURI()).toString();
                if (args[1].equals("exit")) {
                    out.println("parent=" + ProcessHandle.current().pid());
                }
                Process grandchild = new ProcessBuilder(java, "-cp", classes, TestChild.class.getName(),
                        "sleep", "60000").inheritIO().start();
                out.println("grandchild=" + grandchild.pid());
                out.flush();
                if (args[1].equals("sleep")) {
                    Thread.sleep(60000);
                }
            }
            case "touch" -> Files.writeString(Path.of(args[1]), "создано");
            case "mkdirs-and-touch" -> {
                Files.createDirectories(Path.of(args[1]).getParent());
                Files.writeString(Path.of(args[1]), "пересобрано");
            }
            case "delete" -> Files.delete(Path.of(args[1]));
            case "require" -> System.exit(Files.exists(Path.of(args[1])) ? 0
                    : (args.length > 2 ? Integer.parseInt(args[2]) : 1));
            case "hold" -> {
                // порождает потомка, живёт ещё 400 мс и выходит, оставляя потомка живым
                spawnSleeper(out);
                Thread.sleep(400);
            }
            case "chain" -> {
                // порождает промежуточный процесс "hold"; сам живёт долго или выходит после него
                Process mid = new ProcessBuilder(javaCommand(), "-cp", classes(), TestChild.class.getName(), "hold")
                        .inheritIO().start();
                if (args[1].equals("sleep")) {
                    Thread.sleep(60000);
                } else {
                    mid.waitFor();
                }
            }
            case "flood" -> {
                // большой вывод в оба потока: НАЧАЛО, args[1] символов, КОНЕЦ; затем код выхода args[2]
                int n = Integer.parseInt(args[1]);
                out.println("НАЧАЛО-STDOUT");
                err.println("НАЧАЛО-STDERR");
                String line = "x".repeat(99) + "\n";
                for (int i = 0; i < n / 100; i++) {
                    out.print(line);
                    err.print(line);
                }
                out.println("КОНЕЦ-STDOUT");
                err.println("КОНЕЦ-STDERR");
                System.exit(Integer.parseInt(args[2]));
            }
            case "see" -> out.println(Files.exists(Path.of(args[1])) ? "есть" : "нет");
            default -> System.exit(99);
        }
    }
}
