package baton.agent;

import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Подставной CLI вместо codex и claude. Аргументы: сценарий, вид (codex|claude), затем реальные аргументы CLI.
 * Каждый запуск записывается в {@code <сценарий>.inv<N>.json}; поведение вызова берётся из {@code calls[N]}.
 */
public final class StubAgent {

    private StubAgent() {
    }

    public static void main(String[] args) throws Exception {
        if (args[1].equals("sleeper")) {
            Thread.sleep(60000);
            return;
        }
        Path scenarioPath = Path.of(args[0]);
        String kind = args[1];
        List<String> rest = List.of(args).subList(2, args.length);
        Map<String, Object> scenario = Json.object(Json.parse(Files.readString(scenarioPath)));
        PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        PrintStream err = new PrintStream(System.err, true, StandardCharsets.UTF_8);

        int inv = next(scenarioPath, "inv");
        boolean statusCall = rest.equals(List.of("--version")) || rest.equals(List.of("login", "status"))
                || rest.equals(List.of("auth", "status"));
        String stdin = statusCall ? "" : new String(System.in.readAllBytes(), StandardCharsets.UTF_8);
        Object lock = scenario.get("lockFile");
        Map<String, Object> log = new LinkedHashMap<>();
        log.put("kind", kind);
        log.put("cwd", Path.of("").toAbsolutePath().toString());
        log.put("args", new ArrayList<>(rest));
        log.put("stdin", stdin);
        Object outFile = scenario.get("outputFile");
        log.put("outputSoFar", outFile instanceof String of && Files.exists(Path.of(of))
                ? Files.readString(Path.of(of), StandardCharsets.UTF_8) : "");
        log.put("lockHeld", lock instanceof String l && Files.exists(Path.of(l)));
        Files.writeString(Path.of(scenarioPath + ".inv" + inv + ".json"), Json.write(log), StandardCharsets.UTF_8);

        if (rest.equals(List.of("--version"))) {
            if (Boolean.TRUE.equals(scenario.get("hangVersion"))) {
                Thread.sleep(60000);
            }
            out.println(scenario.getOrDefault(kind + "Version", kind + " 0.0.0"));
            return;
        }
        if (rest.equals(List.of("login", "status"))) {
            err.println(scenario.getOrDefault("codexAuth", "Logged in using ChatGPT"));
            return;
        }
        if (rest.equals(List.of("auth", "status"))) {
            out.println(Json.write(scenario.getOrDefault("claudeAuth",
                    Map.of("loggedIn", true, "authMethod", "claude.ai", "apiProvider", "firstParty"))));
            return;
        }

        int call = next(scenarioPath, "call");
        if (call == 0 && scenario.get("editFile") instanceof Map<?, ?> edit) {
            Files.writeString(Path.of(String.valueOf(edit.get("file"))), String.valueOf(edit.get("content")),
                    StandardCharsets.UTF_8);
        }
        List<Object> calls = Json.array(scenario.get("calls"));
        if (call >= calls.size()) {
            err.println("нет сценария для вызова " + call);
            System.exit(97);
        }
        Map<String, Object> b = Json.object(calls.get(call));
        String mode = Json.string(b, "mode");
        if (b.get("writes") instanceof Map<?, ?> writes) {
            for (Map.Entry<?, ?> w : writes.entrySet()) {
                Path target = Path.of("").toAbsolutePath().resolve(String.valueOf(w.getKey()));
                if (target.getParent() != null) {
                    Files.createDirectories(target.getParent());
                }
                Files.writeString(target, String.valueOf(w.getValue()), StandardCharsets.UTF_8);
            }
        }
        if (b.get("flood") instanceof Number n) {
            // большой вывод до основного поведения: НАЧАЛО, n символов, КОНЕЦ — в оба потока
            out.println("НАЧАЛО-STDOUT");
            err.println("НАЧАЛО-STDERR");
            String line = "x".repeat(99) + "\n";
            for (int i = 0; i < n.intValue() / 100; i++) {
                out.print(line);
                err.print(line);
            }
            out.println("КОНЕЦ-STDOUT");
            err.println("КОНЕЦ-STDERR");
            out.flush();
            err.flush();
        }
        switch (mode) {
            case "exit" -> {
                err.println(b.getOrDefault("stderr", "ошибка"));
                System.exit((int) Json.integer(b, "code"));
            }
            case "hang" -> Thread.sleep(60000);
            case "ok", "okThenSpawn" -> {
                String payload = Json.write(b.get("payload"));
                if (kind.equals("codex")) {
                    Files.writeString(Path.of(rest.get(rest.indexOf("-o") + 1)), payload, StandardCharsets.UTF_8);
                } else {
                    Map<String, Object> wrapper = new LinkedHashMap<>();
                    wrapper.put("type", "result");
                    wrapper.put("subtype", "success");
                    wrapper.put("is_error", false);
                    wrapper.put("stop_reason", "end_turn");
                    wrapper.put("structured_output", b.get("payload"));
                    out.println(Json.write(wrapper));
                }
                if (mode.equals("okThenSpawn")) {
                    new ProcessBuilder(ProcessHandle.current().info().command().orElseThrow(), "-cp",
                            System.getProperty("java.class.path"), "baton.agent.StubAgent", scenarioPath.toString(),
                            "sleeper").inheritIO().start();
                }
            }
            case "raw" -> {
                String text = Json.string(b, "text");
                if (kind.equals("codex")) {
                    Files.writeString(Path.of(rest.get(rest.indexOf("-o") + 1)), text, StandardCharsets.UTF_8);
                } else {
                    out.println(text);
                }
            }
            case "badUtf8" -> {
                // код 0, итоговый файл Codex непустой, но содержит повреждённую последовательность UTF-8
                Files.write(Path.of(rest.get(rest.indexOf("-o") + 1)),
                        new byte[] {'{', (byte) 0xFF, (byte) 0xFE, '}'});
            }
            case "noFile" -> {
                // код 0, но итоговый файл не записан
            }
            default -> System.exit(98);
        }
    }

    /** Счётчик в файле рядом со сценарием: вызовы последовательны. */
    private static int next(Path scenario, String name) throws Exception {
        Path counter = Path.of(scenario + "." + name + ".count");
        int value = Files.exists(counter) ? Integer.parseInt(Files.readString(counter).strip()) : 0;
        Files.writeString(counter, Integer.toString(value + 1));
        return value;
    }
}
