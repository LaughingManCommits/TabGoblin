package tabgoblin;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/**
 * The server's background threads. Each is a daemon, so that none of them keeps the process
 * alive once its work is done, and each has a name of its own, so that a thread dump says what it
 * is. Shutdown hooks are not made here: they are not daemons.
 */
final class Daemons {

    private Daemons() {
    }

    /** A daemon thread that runs the work once, not yet started: for a caller that has to note it first. */
    static Thread thread(String name, Runnable work) {
        Thread thread = new Thread(work, name);
        thread.setDaemon(true);
        return thread;
    }

    /** Starts the work on a daemon thread of its own, and returns that thread. */
    static Thread start(String name, Runnable work) {
        Thread thread = thread(name, work);
        thread.start();
        return thread;
    }

    /** A timer with one daemon thread, for work that is to run later or again. */
    static ScheduledExecutorService timer(String name) {
        return Executors.newSingleThreadScheduledExecutor(work -> thread(name, work));
    }
}
