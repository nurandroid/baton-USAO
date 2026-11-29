package baton.agent;

import baton.pipeline.Integrations.CheckCommand;
import baton.pipeline.Integrations.CheckResult;
import baton.pipeline.Integrations.Defect;
import baton.pipeline.Integrations.Plan;
import java.util.List;

/** Тексты заданий ролям. Передаются через stdin в UTF-8. */
final class Prompts {

    private Prompts() {
    }

    static String architect(String spec) {
        return """
                Ты — архитектор. Составь краткий план реализации прототипа по техническому заданию ниже.
                Ты работаешь только на чтение: файлы не создавай и не изменяй.

                Требования к ответу (JSON по заданной схеме):
                - status = "ready", либо "unable" с причиной в message, если задание невыполнимо;
                - text — план на русском языке: что будет создано и как проверяется;
                - externalReviewRecommended — true, если по инженерному стандарту план стоит проверить вне BATON;
                - checks — обязательные проверки: id (уникальный непустой), executable, args (массив строк),
                  timeoutSeconds. Команды должны возвращать ненулевой код при ошибке, например
                  mvnw.cmd verify или pytest. Файлы, которые создаст исполнитель (например mvnw.cmd), указывай
                  без пути; инструменты хоста (java, python) — по имени из PATH.
                - предусмотри README.md с инструкцией локального запуска именно этого прототипа.

                Техническое задание:
                """ + spec;
    }

    static String implement(String spec, Plan plan) {
        return """
                Ты — исполнитель. Реализуй прототип в текущей рабочей папке по техническому заданию и
                утверждённому плану. Работай только внутри этой папки. Git не используй: не коммить, не создавай
                ветки, не отправляй изменения. Сборку и запуск проверок выполнять можно.
                Обязательно создай README.md с инструкцией локального запуска этого прототипа: конкретные шаги
                или команда запуска.

                Ответ — JSON по схеме: status "done" с кратким итогом; "question" — если без существенного
                решения владельца продолжать нельзя (вопрос в message); "unable" — если задание невыполнимо
                (причина в message).

                Техническое задание:
                """ + spec + "\n\nУтверждённый план:\n" + planText(plan);
    }

    static String fix(String spec, Plan plan, List<Defect> defects) {
        StringBuilder sb = new StringBuilder("""
                Ты — исполнитель. Исправь все перечисленные дефекты прототипа в текущей рабочей папке одним
                проходом. Работай только внутри этой папки. Git не используй. После исправления обязательные
                проверки будут запущены заново.
                Ответ — JSON по схеме: status "done", "question" или "unable" (см. причину в message).

                Дефекты:
                """);
        int i = 1;
        for (Defect d : defects) {
            sb.append(i++).append(". [").append(d.source()).append("] ").append(d.description()).append('\n');
        }
        return sb.append("\nТехническое задание:\n").append(spec)
                .append("\n\nУтверждённый план:\n").append(planText(plan)).toString();
    }

    static String review(String spec, Plan plan, List<CheckResult> checks) {
        StringBuilder sb = new StringBuilder("""
                Ты — независимый ревьюер. Проверь прототип в текущей папке, только чтение: ничего не изменяй.
                Сверь результат с техническим заданием и утверждённым планом, оцени результаты проверок
                текущей версии.

                Обязательно проверь инструкцию локального запуска (README.md): она должна объяснять, как локально
                запустить именно этот прототип. Если применимых шагов или команды запуска нет, добавь
                блокирующее замечание (blocking = true).

                Ответ — JSON по схеме: verdict APPROVED (нет блокирующих замечаний), CHANGES_REQUIRED (есть
                блокирующие), либо UNABLE, если проверить невозможно (причина в conclusion); conclusion — заключение;
                findings — замечания с признаком blocking.

                Результаты проверок текущей версии:
                """);
        for (CheckResult r : checks) {
            sb.append("- ").append(r.name()).append(": ").append(r.status()).append(", ").append(r.details());
            if (r.command() != null) {
                sb.append(" (").append(r.command()).append(')');
            }
            sb.append('\n');
        }
        return sb.append("\nТехническое задание:\n").append(spec)
                .append("\n\nУтверждённый план:\n").append(planText(plan)).toString();
    }

    static String planText(Plan plan) {
        StringBuilder sb = new StringBuilder(plan.text()).append("\nОбязательные проверки:\n");
        for (CheckCommand c : plan.checks()) {
            sb.append("- ").append(c.id()).append(": ").append(c.commandLine()).append('\n');
        }
        return sb.toString();
    }
}
