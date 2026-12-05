package baton;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import baton.pipeline.BatonCli;
import baton.proc.RunLock;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class MainTest {

    @TempDir
    Path tmp;

    ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    PrintStream out = new PrintStream(buffer, true, StandardCharsets.UTF_8);

    String settingsFile() throws java.io.IOException {
        Path f = tmp.resolve("settings.json");
        Files.writeString(f, "{\"architect\":{\"model\":\"m1\",\"reasoning\":\"high\"},"
                + "\"executor\":{\"model\":\"m2\",\"reasoning\":\"high\"},"
                + "\"reviewer\":{\"model\":\"m3\",\"reasoning\":\"low\"}}");
        return f.toString();
    }

    String output() {
        return buffer.toString(StandardCharsets.UTF_8);
    }

    @Test
    void noArgumentsPrintsSingleLineBaton() {
        Main.run(new String[0], out);

        assertEquals("БАТОН" + System.lineSeparator(), output());
    }

    @Test
    void ordinaryEntryPointStopsOnApiKeyBeforeAnyCliCallAndReleasesLock() throws Exception {
        Path spec = tmp.resolve("tz.md");
        Files.writeString(spec, "ТЗ");
        Path lock = tmp.resolve("run.lock");

        int code = Main.run(new String[] {spec.toString(), tmp.resolve("proto").toString()}, out, lock,
                Map.of("OPENAI_API_KEY", "sk-секрет", "BATON_SETTINGS", settingsFile()));

        assertEquals(1, code);
        assertTrue(output().contains("ОСТАНОВКА на этапе CLI") && output().contains("OPENAI_API_KEY"), output());
        assertFalse(output().contains("sk-секрет"));
        assertFalse(Files.exists(lock), "замок снят");
        assertFalse(Files.exists(tmp.resolve("proto")));
    }

    @Test
    void gitRepositoryIsUntouchedEvenWhenCreatingEarlyConsoleCopy() throws Exception {
        Path spec = Files.writeString(tmp.resolve("tz.md"), "ТЗ");
        Path repo = Files.createDirectory(tmp.resolve("repo"));
        Path git = Files.createDirectory(repo.resolve(".git"));
        Path parent = repo.resolve("missing-parent");
        Path lock = tmp.resolve("run.lock");

        int code = Main.run(new String[] {spec.toString(), parent.resolve("proto").toString()}, out, lock, Map.of());

        assertEquals(1, code);
        assertTrue(output().contains(git.toString()), output());
        assertFalse(output().contains("[LOCK]"), output());
        assertFalse(Files.exists(lock));
        assertFalse(Files.exists(parent), "console.txt не должен создавать каталоги в репозитории");
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void earlyConsoleCopyDoesNotFollowEvidenceJunctionIntoGitRepository() throws Exception {
        Path spec = tmp.resolve("missing.md");
        Path proto = tmp.resolve("proto");
        Path lock = tmp.resolve("run.lock");
        Path repo = Files.createDirectory(tmp.resolve("repo"));
        Files.createDirectory(repo.resolve(".git"));
        Path logs = Files.createDirectory(repo.resolve("logs"));
        Path junction = tmp.resolve("proto.baton");
        Path cliMarker = tmp.resolve("cli-started");
        Path cli = Files.writeString(tmp.resolve("stub.cmd"),
                "@echo off\r\necho ran> \"" + cliMarker + "\"\r\nexit /b 0\r\n");
        Map<String, String> env = Map.of("BATON_CODEX", cli.toString(), "BATON_CLAUDE", cli.toString(),
                "BATON_SETTINGS", settingsFile());
        Process process = new ProcessBuilder("cmd.exe", "/d", "/c", "mklink", "/J",
                junction.toString(), logs.toString())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assumeTrue(process.waitFor() == 0, "junction не создана");

        try {
            assertEquals(1, Main.run(new String[] {spec.toString(), proto.toString()}, out, lock, env));
            assertTrue(output().contains("ТЗ недоступно: " + spec), output());
            assertFalse(output().contains("[LOCK]") || output().contains("[CLI]"), output());
            assertFalse(Files.exists(cliMarker));
            assertFalse(Files.exists(lock));
            assertFalse(Files.exists(proto));
            try (var entries = Files.walk(logs)) {
                assertEquals(List.of(), entries.filter(path -> !path.equals(logs)).map(logs::relativize).toList());
            }
        } finally {
            Files.delete(junction);
        }
    }

    @Test
    void ordinaryEntryPointReportsMissingCliOnHostWithoutPlanOrExecutor() throws Exception {
        Path spec = tmp.resolve("tz.md");
        Files.writeString(spec, "ТЗ");
        Path lock = tmp.resolve("run.lock");

        int code = Main.run(new String[] {spec.toString(), tmp.resolve("proto").toString()}, out, lock,
                Map.of("BATON_CODEX", "нет-такого-codex-xyz", "BATON_CLAUDE", "нет-такого-claude-xyz",
                        "BATON_SETTINGS", settingsFile()));

        assertEquals(1, code);
        assertTrue(output().contains("недоступен"), output());
        assertFalse(output().contains("Утвердить план"));
        assertFalse(Files.exists(lock));
    }

    @Test
    void ordinaryEntryPointStopsOnMissingSettingsFileBeforeAnyCliCall() throws Exception {
        Path spec = tmp.resolve("tz.md");
        Files.writeString(spec, "ТЗ");
        Path lock = tmp.resolve("run.lock");

        int code = Main.run(new String[] {spec.toString(), tmp.resolve("proto").toString()}, out, lock,
                Map.of("BATON_SETTINGS", tmp.resolve("нет.json").toString()));

        assertEquals(1, code);
        assertTrue(output().contains("ОСТАНОВКА на этапе CLI") && output().contains("файл настроек не найден"),
                output());
        assertFalse(output().contains("Codex CLI:"), "версии CLI не запрашивались");
        assertFalse(Files.exists(lock));
    }

    @Test
    void invalidSettingsPathIsDiagnosedAtCliStageWithoutStackTraceAndWithoutLaunchingCli() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getProperty("os.name").toLowerCase().contains("win"));
        Path spec = tmp.resolve("tz.md");
        Files.writeString(spec, "ТЗ");
        Path markers = Files.createDirectories(tmp.resolve("markers"));
        Path codex = tmp.resolve("codex.cmd");
        Path claude = tmp.resolve("claude.cmd");
        Files.writeString(codex, "@echo off\r\necho ran> \"" + markers.resolve("codex") + "\"\r\nexit /b 0\r\n");
        Files.writeString(claude, "@echo off\r\necho ran> \"" + markers.resolve("claude") + "\"\r\nexit /b 0\r\n");
        Path lock = tmp.resolve("run.lock");

        int code = Main.run(new String[] {spec.toString(), tmp.resolve("proto").toString()}, out, lock,
                Map.of("BATON_SETTINGS", "C:\\настройки\\bad|name.json", "BATON_CODEX", codex.toString(),
                        "BATON_CLAUDE", claude.toString()));

        assertEquals(1, code);
        assertTrue(output().contains("ОСТАНОВКА на этапе CLI") && output().contains("BATON_SETTINGS"), output());
        assertFalse(output().contains("Exception") || output().contains("\tat "), "без стека исключения");
        assertFalse(Files.exists(markers.resolve("codex")) || Files.exists(markers.resolve("claude")),
                "внешний CLI не запускался");
        assertFalse(Files.exists(lock));
    }

    @Test
    void ordinaryEntryPointShowsSixSettingsValuesAtStart() throws Exception {
        Path spec = tmp.resolve("tz.md");
        Files.writeString(spec, "ТЗ");
        int code = Main.run(new String[] {spec.toString(), tmp.resolve("proto").toString()}, out,
                tmp.resolve("run.lock"), Map.of("OPENAI_API_KEY", "x", "BATON_SETTINGS", settingsFile()));
        assertEquals(1, code);
        for (String v : java.util.List.of("m1", "m2", "m3", "high", "low")) {
            assertTrue(output().contains(v), v + ": " + output());
        }
    }

    @Test
    void secondInstanceWithOtherFolderIsRejectedBeforeFirstExternalCall() throws Exception {
        Path spec = tmp.resolve("tz.md");
        Files.writeString(spec, "ТЗ");
        Path lock = tmp.resolve("run.lock");
        RunLock first = RunLock.acquire(lock, "первая папка");

        int code = Main.run(new String[] {spec.toString(), tmp.resolve("другая-папка").toString()}, out, lock,
                Map.of());

        assertEquals(1, code);
        assertTrue(output().contains(lock.toString()));
        assertFalse(output().contains("[CLI]"), "проверки CLI не запускались");
        assertFalse(Files.exists(tmp.resolve("другая-папка")));
        assertTrue(Files.exists(lock), "чужой замок не тронут");
        first.release();
    }

    @Test
    void processDoesNotCallSystemExitWhileJvmIsAlreadyShuttingDownOnCtrlC() {
        org.junit.jupiter.api.Assertions.assertTrue(Main.shouldExit(1, false), "обычная ошибка — код выхода процесса");
        org.junit.jupiter.api.Assertions.assertFalse(Main.shouldExit(1, true),
                "после Ctrl+C System.exit заблокировал бы завершение хука до таймаута");
        org.junit.jupiter.api.Assertions.assertFalse(Main.shouldExit(0, false));
    }

    @Test
    void lockFileCannotBeRedirectedWithSystemProperty() {
        String old = System.getProperty("baton.lock");
        System.setProperty("baton.lock", tmp.resolve("custom.lock").toString());
        try {
            Path expected = Path.of(System.getProperty("user.home"), ".baton", "run.lock");
            assertEquals(expected, BatonCli.defaultLockFile());
        } finally {
            if (old == null) {
                System.clearProperty("baton.lock");
            } else {
                System.setProperty("baton.lock", old);
            }
        }
    }

    @Test
    void consoleOutputIsDuplicatedToUtf8FileInEvidenceFolderRegardlessOfConsoleCharset() throws Exception {
        Path spec = tmp.resolve("tz.md");
        Files.writeString(spec, "ТЗ");
        Path proto = tmp.resolve("proto");
        java.nio.charset.Charset cp866 = java.nio.charset.Charset.forName("IBM866");
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        PrintStream console = new PrintStream(raw, true, cp866);

        int code = Main.run(new String[] {spec.toString(), proto.toString()}, console, tmp.resolve("run.lock"),
                Map.of("OPENAI_API_KEY", "sk-секрет", "BATON_SETTINGS", settingsFile()));

        assertEquals(1, code);
        assertFalse(Files.exists(proto), "целевая папка не создана");
        Path folder;
        try (var runs = Files.list(tmp.resolve("proto.baton"))) {
            folder = runs.findFirst().orElseThrow();
        }
        String file = Files.readString(folder.resolve("console.txt"), StandardCharsets.UTF_8);
        assertEquals(raw.toString(cp866), new String(file.getBytes(cp866), cp866),
                "файл — тот же текст, что показан в консоли, но без потерь символов вне её кодировки");
        assertTrue(file.contains("ОСТАНОВКА на этапе CLI") && file.contains("OPENAI_API_KEY"), file);
        assertFalse(file.contains("sk-секрет"));
    }
}
