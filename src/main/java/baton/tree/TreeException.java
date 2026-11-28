package baton.tree;

import java.nio.file.Path;

/** Дерево нельзя принять: ссылка, junction, нечитаемый или неподдерживаемый элемент. Сообщение содержит путь. */
public final class TreeException extends Exception {

    public TreeException(String reason, Path path) {
        super(reason + ": " + path);
    }

    public TreeException(String reason, Path path, Throwable cause) {
        super(reason + ": " + path + " (" + cause.getMessage() + ")", cause);
    }
}
