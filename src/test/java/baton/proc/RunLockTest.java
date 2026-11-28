package baton.proc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RunLockTest {

    @TempDir
    Path tmp;

    @Test
    void secondAcquireIsRejectedWhileHeldAndReportsPath() throws Exception {
        Path file = tmp.resolve("sub/baton.lock");
        RunLock first = RunLock.acquire(file, "цель A");
        assertTrue(Files.exists(file));
        RunLock.Held held = assertThrows(RunLock.Held.class, () -> RunLock.acquire(file, "цель B"));
        assertEquals(file, held.path());
        assertTrue(held.getMessage().contains(file.toString()));
        assertTrue(first.release());
        assertFalse(Files.exists(file));
        RunLock.acquire(file, "цель B").release();
    }

    @Test
    void unconfirmedStopKeepsFileUntilRemovedManually() throws Exception {
        Path file = tmp.resolve("baton.lock");
        RunLock lock = RunLock.acquire(file, "A");
        lock.markUnconfirmed();
        assertFalse(lock.release(), "замок не снимается при неподтверждённой остановке");
        assertTrue(Files.exists(file));
        assertThrows(RunLock.Held.class, () -> RunLock.acquire(file, "B"));
        Files.delete(file);
        RunLock.acquire(file, "B").release();
    }

    @Test
    void lockIsCommonRegardlessOfTarget() throws Exception {
        Path file = tmp.resolve("baton.lock");
        RunLock a = RunLock.acquire(file, "папка-1");
        assertThrows(RunLock.Held.class, () -> RunLock.acquire(file, "папка-2"));
        a.release();
    }
}
