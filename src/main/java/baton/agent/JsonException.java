package baton.agent;

/** Документ не является корректным JSON либо не соответствует ожидаемой форме. */
public final class JsonException extends Exception {

    public JsonException(String message) {
        super(message);
    }
}
