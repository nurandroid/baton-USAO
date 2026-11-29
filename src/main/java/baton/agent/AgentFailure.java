package baton.agent;

/** Технический сбой внешнего вызова: запуск, таймаут, код выхода, некорректный или усечённый ответ. */
public class AgentFailure extends Exception {

    public AgentFailure(String message) {
        super(message);
    }
}
