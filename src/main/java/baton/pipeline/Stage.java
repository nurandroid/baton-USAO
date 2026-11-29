package baton.pipeline;

/** Этапы конвейера, показываемые в терминале. */
public enum Stage {
    INTAKE("приём задания"),
    LOCK("замок единственного запуска"),
    CLI("проверка CLI"),
    PLAN("план"),
    ENVIRONMENT("проверка окружения"),
    APPROVAL("утверждение плана"),
    EXECUTE("реализация"),
    CHECKS("обязательные проверки"),
    REVIEW("независимое ревью"),
    FIX("исправление"),
    SAVE("сохранение результатов"),
    DONE("завершено");

    private final String title;

    Stage(String title) {
        this.title = title;
    }

    public String title() {
        return title;
    }
}
