# AGENTS.md

Проект «БАТОН» MVP v0.1. Документация и ТЗ — в `docs/`.
Текущее утверждённое ТЗ находится в [docs/current-task.md](docs/current-task.md).
Инженерный стандарт: docs/AI-Assisted-Engineering-Standard.md (v1.2). Другие версии не использовать.
Временные worktree для ревью удалять после закрытия TASK (git worktree remove).

## Стек
- Java 25, Maven (одномодульный проект), JUnit 5.

## Сборка и тесты
- Claude (Bash): `./mvnw verify`
- Windows / CI: `mvnw.cmd verify`

## Правила
- Сначала тест, затем реализация.
- Работай строго в границах переданного задания.
- Не добавляй зависимости и абстракции без необходимости.
- Не выполняй Git-операции, изменяющие индекс, ветки или историю (commit, push, checkout, merge, rebase).
- Если задание невыполнимо — верни UNABLE с причиной.
