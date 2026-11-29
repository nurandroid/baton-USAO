package baton.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import baton.pipeline.Integrations.CheckCommand;
import baton.pipeline.Integrations.Plan;
import baton.proc.CancelToken;
import baton.proc.ProcessRunner;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Проверка инструментов хоста, в том числе заглушки Python из Microsoft Store. */
class HostEnvironmentTest {

    @TempDir
    Path tmp;

    Path storeStub;
    Path realPython;
    Path brokenPython;

    @BeforeEach
    void setUp() throws IOException {
        assumeTrue(System.getProperty("os.name").toLowerCase().contains("win"));
        storeStub = tmp.resolve("stub").resolve("python.cmd");
        Files.createDirectories(storeStub.getParent());
        Files.writeString(storeStub, "@echo off\r\necho Python was not found; run without arguments to install "
                + "from the Microsoft Store, or disable this shortcut from Settings 1>&2\r\nexit /b 9009\r\n");
        realPython = tmp.resolve("real").resolve("python.cmd");
        Files.createDirectories(realPython.getParent());
        Files.writeString(realPython, "@echo off\r\necho Python 3.12.1\r\nexit /b 0\r\n");
        brokenPython = tmp.resolve("broken").resolve("python.cmd");
        Files.createDirectories(brokenPython.getParent());
        Files.writeString(brokenPython, "@echo off\r\necho something else\r\nexit /b 0\r\n");
    }

    static Plan planWith(String executable) {
        return new Plan("План", false, List.of(new CheckCommand("tests", executable, List.of("-m", "pytest"),
                Duration.ofSeconds(60))));
    }

    HostEnvironment env(List<Path> found) {
        return new HostEnvironment(new ProcessRunner(), new CancelToken(), tmp, exe -> found);
    }

    @Test
    void microsoftStoreStubIsRejectedWhenNoWorkingInterpreterExists() throws Exception {
        List<String> problems = env(List.of(storeStub)).problems(planWith("python"));
        assertEquals(1, problems.size(), problems.toString());
        assertTrue(problems.get(0).contains("Microsoft Store"), problems.get(0));
        assertTrue(problems.get(0).contains("python"), problems.get(0));
    }

    @Test
    void workingPythonIsAccepted() throws Exception {
        assertEquals(List.of(), env(List.of(realPython)).problems(planWith("python")));
        assertEquals(List.of(), env(List.of(realPython)).problems(planWith("python3")));
    }

    @Test
    void stubResolvedFirstStopsEvenIfWorkingPythonIsLaterInPath() throws Exception {
        List<String> problems = env(List.of(storeStub, realPython)).problems(planWith("python"));
        assertEquals(1, problems.size(), problems.toString());
        assertTrue(problems.get(0).contains("Microsoft Store"), problems.get(0));
        assertTrue(problems.get(0).contains(storeStub.toString()), "названа заглушка, которую запустит BATON");
    }

    @Test
    void workingPythonResolvedFirstIsAcceptedEvenIfStubIsLater() throws Exception {
        assertEquals(List.of(), env(List.of(realPython, storeStub)).problems(planWith("python")));
    }

    @Test
    void executableThatDoesNotReportPythonVersionIsRejected() throws Exception {
        assertEquals(1, env(List.of(brokenPython)).problems(planWith("python")).size());
    }

    @Test
    void missingInterpreterIsReportedAsNotFound() throws Exception {
        List<String> problems = env(List.of()).problems(planWith("python"));
        assertEquals(1, problems.size());
        assertTrue(problems.get(0).contains("не найден"), problems.get(0));
    }

    @Test
    void otherToolsDoNotNeedVersionProbe() throws Exception {
        assertEquals(List.of(), env(List.of(storeStub)).problems(planWith("java")));
    }

    // ---------- фиксация проверенного интерпретатора ----------

    @Test
    void pinReplacesHostToolByVerifiedAbsolutePathAndKeepsOtherPlanFields() throws Exception {
        HostEnvironment env = env(List.of(realPython, storeStub));
        Plan plan = planWith("python");
        assertEquals(List.of(), env.problems(plan));
        Plan pinned = env.pin(plan);
        CheckCommand c = pinned.checks().get(0);
        assertEquals(realPython.toAbsolutePath().toString(), c.executable());
        assertEquals(plan.checks().get(0).id(), c.id());
        assertEquals(plan.checks().get(0).args(), c.args());
        assertEquals(plan.checks().get(0).timeout(), c.timeout());
        assertEquals(plan.text(), pinned.text());
        assertTrue(c.commandLine().contains(realPython.toString()), "путь виден в записи команды");
    }

    @Test
    void pinUsesTheSameFileThatWasVerifiedEvenIfPathResolutionChangesLater() throws Exception {
        int[] calls = {0};
        HostEnvironment env = new HostEnvironment(new ProcessRunner(), new CancelToken(), tmp,
                exe -> calls[0]++ == 0 ? List.of(realPython) : List.of(storeStub));
        assertEquals(List.of(), env.problems(planWith("python")));
        assertEquals(realPython.toAbsolutePath().toString(), env.pin(planWith("python")).checks().get(0).executable());
    }

    @Test
    void pinKeepsExplicitProjectFilesForExecutionFromThePrototypeCopy() throws Exception {
        Plan plan = new Plan("План", false, List.of(
                new CheckCommand("a", "mvnw.cmd", List.of("verify"), Duration.ofSeconds(60)),
                new CheckCommand("b", ".\\scripts\\run.cmd", List.of(), Duration.ofSeconds(60))));
        assertEquals(plan.checks(), env(List.of(storeStub)).pin(plan).checks());
    }

    @Test
    void pinFixesOtherHostToolsToTheirFirstResolvedPath() throws Exception {
        Path java = tmp.resolve("tools").resolve("java.exe");
        Files.createDirectories(java.getParent());
        Files.writeString(java, "x");
        Plan pinned = env(List.of(java)).pin(planWith("java"));
        assertEquals(java.toAbsolutePath().toString(), pinned.checks().get(0).executable());
    }
}
