package tabgoblin;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class LockoutTest {

    private final AtomicLong now = new AtomicLong(1_000_000);
    private final Lockout lockout = new Lockout(3, 60_000, now::get);

    @Test
    void shutsWhenAsManyHaveFailedWithinTheWindowAsAreAllowed() {
        lockout.failed();
        lockout.failed();
        assertFalse(lockout.shut(), "two of three");
        lockout.failed();
        assertTrue(lockout.shut(), "three of three");
    }

    @Test
    void opensAgainWhenTheOldestIsOlderThanTheWindow() {
        lockout.failed();
        now.addAndGet(30_000);
        lockout.failed();
        lockout.failed();
        assertTrue(lockout.shut());
        now.addAndGet(30_000);
        assertTrue(lockout.shut(), "the oldest is exactly as old as the window: still counted");
        now.addAndGet(1);
        assertFalse(lockout.shut(), "the oldest has left the window");
    }

    @Test
    void failuresSpreadWiderThanTheWindowNeverShutIt() {
        for (int i = 0; i < 10; i++) {
            lockout.failed();
            now.addAndGet(30_001);
            assertFalse(lockout.shut(), "failure " + i);
        }
    }
}
