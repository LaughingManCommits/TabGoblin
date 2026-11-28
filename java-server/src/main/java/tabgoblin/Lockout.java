package tabgoblin;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.function.LongSupplier;

/**
 * Failed proofs counted over a sliding window of time. When as many have failed within the window
 * as are allowed, the lockout is shut until the oldest of them is older than the window. The
 * extension's pairing and the agents' processes each have one of their own.
 */
final class Lockout {

    private final int max;
    private final long windowMs;
    private final LongSupplier clock;
    private final Deque<Long> failures = new ArrayDeque<>();

    Lockout(int max, long windowMs) {
        this(max, windowMs, System::currentTimeMillis);
    }

    /** With a clock of the caller's, for a test. */
    Lockout(int max, long windowMs, LongSupplier clock) {
        this.max = max;
        this.windowMs = windowMs;
        this.clock = clock;
    }

    /** Counts one failed proof, now. */
    synchronized void failed() {
        long now = clock.getAsLong();
        failures.addLast(now);
        forgetBefore(now);
    }

    /** Whether as many proofs have failed within the window as are allowed. */
    synchronized boolean shut() {
        forgetBefore(clock.getAsLong());
        return failures.size() >= max;
    }

    private void forgetBefore(long now) {
        while (!failures.isEmpty() && now - failures.peekFirst() > windowMs) {
            failures.removeFirst();
        }
    }
}
