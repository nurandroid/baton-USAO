package baton.pipeline;

import baton.tree.TreeSnapshot;
import java.nio.file.Path;

/** Отпечаток исходного дерева: SHA-256 по типам, путям и содержимому. */
public final class TreeFingerprint implements Integrations.Fingerprints {

    @Override
    public String of(Path dir) throws Exception {
        return TreeSnapshot.of(dir).fingerprint();
    }
}
