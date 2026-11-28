package baton.proc;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/** Запрос на запуск: исполняемый файл, аргументы, рабочая папка, текст stdin (UTF-8) и предел времени. */
public record ProcessRequest(String executable, List<String> args, Path workDir, String stdin, Duration timeout) {
}
