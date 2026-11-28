package tabgoblin;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.function.BooleanSupplier;

/** What the tests of the server share: waiting for a condition, and a port of their own. */
final class TestSupport {

    /** How long {@link #await} waits before the test fails. */
    static final long AWAIT_MS = 10_000;

    private TestSupport() {
    }

    /** Waits until the condition holds, and fails the test with what it waited for if it does not. */
    static void await(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.currentTimeMillis() + AWAIT_MS;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(condition.getAsBoolean(), "not reached in time: " + what);
    }

    /** Waits until the condition holds, and fails the test if it does not. */
    static void await(BooleanSupplier condition) throws InterruptedException {
        await(condition, "the condition");
    }

    /** A port on the loopback address that nothing listens on at the moment, for a server of the test's own. */
    static int freePort() throws IOException {
        for (int attempt = 0; attempt < 50; attempt++) {
            int port = 20_000 + (int) (Math.random() * 30_000);
            try (ServerSocket probe = new ServerSocket(port, 1, Ports.loopback())) {
                probe.setReuseAddress(true);
                return port;
            } catch (IOException e) {
                // taken: another
            }
        }
        throw new IOException("no free port found");
    }

    /** Runs the server's loop on a thread of its own, as {@code McpMain} does. */
    static Hub serving(Hub hub) {
        Daemons.start("test-hub", hub::serve);
        return hub;
    }
}
