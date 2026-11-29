package baton.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Файл настроек BATON: модель и уровень рассуждений для архитектора, исполнителя и ревьюера. */
class SettingsTest {

    static final String EXAMPLE = """
            {
              "architect": {"model": "gpt-arch", "reasoning": "high"},
              "executor":  {"model": "claude-exec", "reasoning": "medium"},
              "reviewer":  {"model": "gpt-rev", "reasoning": "xhigh"}
            }
            """;

    @TempDir
    Path tmp;

    Path file(String text) throws IOException {
        Path f = tmp.resolve("settings.json");
        Files.writeString(f, text);
        return f;
    }

    @Test
    void readsSixValuesForThreeRoles() throws Exception {
        Settings.Loaded l = Settings.load(file(EXAMPLE));
        assertEquals(List.of(), l.problems());
        Settings s = l.settings();
        assertEquals(new RoleSettings("gpt-arch", "high"), s.architect());
        assertEquals(new RoleSettings("claude-exec", "medium"), s.executor());
        assertEquals(new RoleSettings("gpt-rev", "xhigh"), s.reviewer());
    }

    @Test
    void architectAndReviewerMayDiffer() throws Exception {
        Settings s = Settings.load(file(EXAMPLE)).settings();
        assertTrue(!s.architect().equals(s.reviewer()));
    }

    @Test
    void describeShowsAllSixValues() throws Exception {
        String text = String.join("\n", Settings.load(file(EXAMPLE)).settings().describe());
        for (String v : List.of("gpt-arch", "high", "claude-exec", "medium", "gpt-rev", "xhigh")) {
            assertTrue(text.contains(v), v + " в " + text);
        }
        assertTrue(text.contains("архитектор") && text.contains("исполнитель") && text.contains("ревьюер"));
    }

    @Test
    void missingFileIsReportedWithPathAndHint() {
        Settings.Loaded l = Settings.load(tmp.resolve("нет.json"));
        assertNull(l.settings());
        assertTrue(l.problems().get(0).contains("нет.json") && l.problems().get(0).contains("не найден"),
                l.problems().toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "", "не json", "[]", "{}",
        "{\"architect\":{\"model\":\"m\",\"reasoning\":\"high\"},\"executor\":{\"model\":\"m\",\"reasoning\":\"high\"}}",
        "{\"architect\":{\"model\":\"m\"},\"executor\":{\"model\":\"m\",\"reasoning\":\"high\"},"
                + "\"reviewer\":{\"model\":\"m\",\"reasoning\":\"high\"}}",
        "{\"architect\":{\"model\":\" \",\"reasoning\":\"high\"},\"executor\":{\"model\":\"m\",\"reasoning\":\"high\"},"
                + "\"reviewer\":{\"model\":\"m\",\"reasoning\":\"high\"}}",
        "{\"architect\":{\"model\":7,\"reasoning\":\"high\"},\"executor\":{\"model\":\"m\",\"reasoning\":\"high\"},"
                + "\"reviewer\":{\"model\":\"m\",\"reasoning\":\"high\"}}",
        "{\"architect\":{\"model\":\"m\",\"reasoning\":\"max\"},\"executor\":{\"model\":\"m\",\"reasoning\":\"high\"},"
                + "\"reviewer\":{\"model\":\"m\",\"reasoning\":\"high\"}}",
        "{\"architect\":{\"model\":\"m\",\"reasoning\":\"high\"},\"executor\":{\"model\":\"m\",\"reasoning\":\"minimal\"},"
                + "\"reviewer\":{\"model\":\"m\",\"reasoning\":\"high\"}}",
        "{\"architect\":{\"model\":\"m\",\"reasoning\":\"high\",\"extra\":1},\"executor\":{\"model\":\"m\","
                + "\"reasoning\":\"high\"},\"reviewer\":{\"model\":\"m\",\"reasoning\":\"high\"}}",
        "{\"architect\":{\"model\":\"m\",\"reasoning\":\"high\"},\"executor\":{\"model\":\"m\",\"reasoning\":\"high\"},"
                + "\"reviewer\":{\"model\":\"m\",\"reasoning\":\"high\"},\"revewer\":{}}"})
    void incompleteOrIncorrectSettingsAreRejectedWithUnderstandableReason(String text) throws Exception {
        Settings.Loaded l = Settings.load(file(text));
        assertNull(l.settings(), text);
        assertTrue(!l.problems().isEmpty());
        assertTrue(l.problems().stream().allMatch(p -> p.length() > 10), l.problems().toString());
    }

    @Test
    void allProblemsAreCollectedNotOnlyTheFirst() throws Exception {
        Settings.Loaded l = Settings.load(file("{\"architect\":{\"model\":\"\",\"reasoning\":\"bogus\"}}"));
        String all = String.join("\n", l.problems());
        assertTrue(all.contains("архитектор") && all.contains("исполнитель") && all.contains("ревьюер"), all);
        assertTrue(all.contains("bogus"), all);
    }

    @Test
    void levelsAreCheckedAgainstTheCliOfTheRole() throws Exception {
        // «max» бывает только у Claude (исполнитель), «minimal» — только у Codex (архитектор, ревьюер)
        String ok = "{\"architect\":{\"model\":\"m\",\"reasoning\":\"minimal\"},"
                + "\"executor\":{\"model\":\"m\",\"reasoning\":\"max\"},"
                + "\"reviewer\":{\"model\":\"m\",\"reasoning\":\"minimal\"}}";
        assertNotNull(Settings.load(file(ok)).settings());
    }

    @Test
    void configReadsFileOnceAndLaterEditsDoNotChangeIt() throws Exception {
        Path f = file(EXAMPLE);
        CliConfig config = CliConfig.fromEnvironment(Map.of("BATON_SETTINGS", f.toString(), "PATH", ""), tmp);
        Files.writeString(f, EXAMPLE.replace("gpt-arch", "изменено").replace("\"reasoning\": \"high\"", "\"reasoning\": \"low\""));
        assertEquals("gpt-arch", config.settings().architect().model());
        assertEquals("high", config.settings().architect().reasoning());
        CliConfig next = CliConfig.fromEnvironment(Map.of("BATON_SETTINGS", f.toString(), "PATH", ""), tmp);
        assertEquals("изменено", next.settings().architect().model(), "новый запуск видит новые значения");
    }

    @Test
    void defaultLocationIsBatonDirectoryInHome() throws Exception {
        Files.createDirectories(tmp.resolve(".baton"));
        Files.writeString(tmp.resolve(".baton/settings.json"), EXAMPLE);
        CliConfig config = CliConfig.fromEnvironment(Map.of("PATH", ""), tmp);
        assertEquals(tmp.resolve(".baton").resolve("settings.json"), config.settingsFile());
        assertEquals("gpt-rev", config.settings().reviewer().model());
    }

    @Test
    void invalidFileLeavesConfigWithoutSettingsAndWithProblems() throws Exception {
        CliConfig config = CliConfig.fromEnvironment(
                Map.of("BATON_SETTINGS", file("{}").toString(), "PATH", ""), tmp);
        assertNull(config.settings());
        assertTrue(config.settingsProblems().size() >= 3);
    }
}
