package baton.pipeline;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Поток вывода BATON: принимает текст в UTF-8, передаёт его консоли в её кодировке и дублирует без потерь в файл
 * UTF-8, не зависящий от кодовой страницы консоли (символ, которого нет в кодировке консоли, там заменяется на «?»,
 * а в файле сохраняется). Пока файл не назначен ({@link #attach}), текст накапливается в памяти. Сбой записи копии
 * консоль не затрагивает.
 */
public final class ConsoleCopy extends OutputStream {

    private final OutputStream console;
    private final CharsetDecoder decoder;
    private ByteBuffer pending = ByteBuffer.allocate(0);
    private final StringBuilder buffered = new StringBuilder();
    private Path file;
    private String error;

    private final Charset consoleCharset;

    public ConsoleCopy(OutputStream console, Charset consoleCharset) {
        this.console = console;
        this.consoleCharset = consoleCharset;
        this.decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE);
    }

    @Override
    public void write(int b) throws IOException {
        write(new byte[] {(byte) b}, 0, 1);
    }

    @Override
    public synchronized void write(byte[] b, int off, int len) throws IOException {
        ByteBuffer all = ByteBuffer.allocate(pending.remaining() + len);
        all.put(pending).put(b, off, len).flip();
        CharBuffer chars = CharBuffer.allocate(all.remaining() + 1);
        decoder.decode(all, chars, false);
        chars.flip();
        pending = ByteBuffer.allocate(all.remaining()).put(all).flip(); // незавершённый многобайтный символ
        String text = chars.toString();
        byte[] forConsole = text.getBytes(consoleCharset);
        console.write(forConsole, 0, forConsole.length);
        emit(text);
    }

    @Override
    public void flush() throws IOException {
        console.flush();
    }

    /** Назначает файл копии: накопленный текст записывается первым. */
    public synchronized void attach(Path target) {
        if (file != null) {
            return;
        }
        file = target;
        String text = buffered.toString();
        buffered.setLength(0);
        emit(text);
    }

    public synchronized boolean attached() {
        return file != null;
    }

    /** Причина неудачной записи копии или null. */
    public synchronized String error() {
        return error;
    }

    private void emit(String text) {
        if (text.isEmpty()) {
            return;
        }
        if (file == null) {
            buffered.append(text);
            return;
        }
        try {
            Files.writeString(file, text, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException e) {
            error = e.getMessage();
        }
    }
}
