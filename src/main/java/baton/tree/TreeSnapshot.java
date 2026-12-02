package baton.tree;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Снимок дерева: обычные файлы и каталоги (включая пустые) с SHA-256 содержимого файлов.
 * Символические ссылки, Windows junction и нечитаемые элементы отклоняются.
 */
public final class TreeSnapshot {

    public enum Kind { DIR, FILE }

    public record Entry(Kind kind, long size, String digest) {
    }

    /** Открытие файла для чтения; подменяется в испытаниях нечитаемых элементов. */
    @FunctionalInterface
    public interface Opener {
        InputStream open(Path file) throws IOException;
    }

    /**
     * Каталоги, создаваемые сборкой и запуском, а не исполнителем: {@code target} в корне (Maven),
     * {@code __pycache__} и {@code .pytest_cache} на любой глубине. Они не входят в снимок, отпечаток и копию:
     * иначе проверка, пересобирающая артефакт, считалась бы порчей исходного файла.
     */
    public static boolean isGenerated(String relativePath) {
        String rel = relativePath.replace('\\', '/');
        String name = rel.substring(rel.lastIndexOf('/') + 1);
        return rel.equals("target") || name.equals("__pycache__") || name.equals(".pytest_cache");
    }

    private final Map<String, Entry> entries;

    private TreeSnapshot(Map<String, Entry> entries) {
        this.entries = entries;
    }

    public static TreeSnapshot of(Path root) throws TreeException {
        return of(root, Files::newInputStream);
    }

    public static TreeSnapshot of(Path root, Opener opener) throws TreeException {
        Map<String, Entry> map = new TreeMap<>();
        BasicFileAttributes attrs = attributes(root);
        if (attrs.isSymbolicLink() || attrs.isOther()) {
            throw new TreeException("корень — символическая ссылка или junction", root);
        }
        if (!attrs.isDirectory()) {
            throw new TreeException("корень не является каталогом", root);
        }
        walk(root, root, opener, map);
        return new TreeSnapshot(map);
    }

    /** SHA-256 с однозначным кодированием: тип, длина и байты относительного пути, размер и хеш файла. */
    public String fingerprint() {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream data = new DataOutputStream(bytes);
            for (Map.Entry<String, Entry> e : entries.entrySet()) {
                byte[] path = e.getKey().getBytes(StandardCharsets.UTF_8);
                data.writeByte(e.getValue().kind() == Kind.DIR ? 1 : 2);
                data.writeInt(path.length);
                data.write(path);
                if (e.getValue().kind() == Kind.FILE) {
                    data.writeLong(e.getValue().size());
                    data.write(HexFormat.of().parseHex(e.getValue().digest()));
                }
            }
            return HexFormat.of().formatHex(sha256().digest(bytes.toByteArray()));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Проверяет, что каждый элемент снимка в {@code root} на месте и не изменён.
     * Новые элементы допустимы. Возвращает описание первого нарушения.
     */
    public Optional<String> firstViolationIn(Path root) {
        try {
            BasicFileAttributes rootAttrs = Files.readAttributes(root, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (rootAttrs.isSymbolicLink() || rootAttrs.isOther()) {
                return Optional.of("корень копии заменён ссылкой или junction: " + root);
            }
            if (!rootAttrs.isDirectory()) {
                return Optional.of("корень копии заменён не каталогом: " + root);
            }
        } catch (IOException ex) {
            return Optional.of("корень копии удалён или недоступен: " + root);
        }
        for (Map.Entry<String, Entry> e : entries.entrySet()) {
            Path path = root.resolve(e.getKey());
            BasicFileAttributes attrs;
            try {
                attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (IOException ex) {
                return Optional.of("исходный элемент удалён или недоступен: " + e.getKey());
            }
            if (attrs.isSymbolicLink() || attrs.isOther()) {
                return Optional.of("исходный элемент заменён ссылкой: " + e.getKey());
            }
            if (e.getValue().kind() == Kind.DIR) {
                if (!attrs.isDirectory()) {
                    return Optional.of("исходный каталог заменён: " + e.getKey());
                }
            } else {
                if (!attrs.isRegularFile()) {
                    return Optional.of("исходный файл заменён: " + e.getKey());
                }
                try {
                    if (attrs.size() != e.getValue().size()
                            || !digest(path, Files::newInputStream).equals(e.getValue().digest())) {
                        return Optional.of("исходный файл изменён: " + e.getKey());
                    }
                } catch (IOException ex) {
                    return Optional.of("исходный файл нечитаем: " + e.getKey());
                }
            }
        }
        return Optional.empty();
    }

    public int size() {
        return entries.size();
    }

    private static void walk(Path root, Path dir, Opener opener, Map<String, Entry> out) throws TreeException {
        List<Path> children = new ArrayList<>();
        try (var stream = Files.newDirectoryStream(dir)) {
            stream.forEach(children::add);
        } catch (IOException e) {
            throw new TreeException("каталог нечитаем", dir, e);
        }
        for (Path child : children) {
            BasicFileAttributes attrs = attributes(child);
            String rel = root.relativize(child).toString().replace('\\', '/');
            if (attrs.isDirectory() && !attrs.isSymbolicLink() && isGenerated(rel)) {
                continue;
            }
            if (attrs.isSymbolicLink() || attrs.isOther()) {
                throw new TreeException("символическая ссылка, junction или особый элемент не поддерживается", child);
            } else if (attrs.isDirectory()) {
                out.put(rel, new Entry(Kind.DIR, 0, ""));
                walk(root, child, opener, out);
            } else if (attrs.isRegularFile()) {
                try {
                    out.put(rel, new Entry(Kind.FILE, attrs.size(), digest(child, opener)));
                } catch (IOException e) {
                    throw new TreeException("файл нечитаем", child, e);
                }
            } else {
                throw new TreeException("неподдерживаемый элемент", child);
            }
        }
    }

    private static BasicFileAttributes attributes(Path path) throws TreeException {
        try {
            return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException e) {
            throw new TreeException("элемент недоступен", path, e);
        }
    }

    private static String digest(Path file, Opener opener) throws IOException {
        MessageDigest md = sha256();
        try (InputStream in = opener.open(file)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) >= 0) {
                md.update(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
