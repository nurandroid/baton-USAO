package baton.agent;

import baton.proc.CancelToken;
import baton.proc.ProcessRunner;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

/**
 * Ручная живая проверка разрешений Claude на итоговой конфигурации BATON (не запускается в {@code verify}).
 * Использование: {@code LivePermissionProbe <папка-репозитория>}; печатает сырой JSON ответа Claude,
 * включая {@code permission_denials}.
 */
public final class LivePermissionProbe {

    private LivePermissionProbe() {
    }

    public static void main(String[] args) throws Exception {
        Path repo = Path.of(args[0]);
        CliConfig config = CliConfig.fromEnvironment(System.getenv());
        String prompt = Files.readString(Path.of(args[1]));
        AgentProcess process = new AgentProcess(new ProcessRunner(), new CancelToken());
        var result = process.run(config.claude(), ClaudeExecutor.arguments(config), repo, prompt,
                Duration.ofMinutes(10), "проверка разрешений Claude");
        System.out.println(result.stdout());
    }
}
