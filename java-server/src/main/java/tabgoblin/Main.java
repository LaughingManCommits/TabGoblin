package tabgoblin;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Entry point. One jar, started in three ways: by an agent, for one command of the command line
 * ({@link Cli}), whose process passes the command on to the one server ({@link Link}); by such a
 * process, as the one server ({@link Hub}), which runs every agent's commands and has one localhost
 * WebSocket the Chrome extension connects to ({@link Agent}); and by the user, for the server's
 * window or the pairing token.
 *
 * <pre>
 *   java -jar tabgoblin.jar status --agent a  what an agent runs: one command, one JSON answer
 *   java -jar tabgoblin.jar --panel          show the server's window
 *   java -jar tabgoblin.jar --show-token     print the pairing token for the extension popup
 *   java -jar tabgoblin.jar --rotate-token   replace the pairing token (pair the extension again)
 *   java -jar tabgoblin.jar --help           the above, and how to stop it
 * </pre>
 */
public final class Main {

    static final int DEFAULT_PORT = 47821;
    /** Id of the unpacked extension; fixed by the "key" in chrome-extension/manifest.json. */
    static final String DEFAULT_EXTENSION_ORIGIN = "chrome-extension://hipkpjlbggddmiognhmjnfihcgimjfop";

    private Main() {
    }

    public static void main(String[] args) throws Exception {
        // stdout carries a command's one answer and nothing else. Keep the real stream for it and
        // point everything else (libraries, stray prints) at stderr.
        PrintStream stdout = System.out;
        System.setOut(System.err);
        System.setProperty("org.slf4j.simpleLogger.defaultLogLevel", "warn");

        if (Cli.handles(args)) {
            // A command of the command line: one tool call for an agent, through the link to the one server.
            Cli cli = new Cli(stdout, System.err, System.in, Main::commandLink);
            // Ended while its command runs, it tells the server to stop it, and says that the outcome is unknown.
            Runtime.getRuntime().addShutdownHook(new Thread(cli::cancelled, "tabgoblin-cli-cancel"));
            int code = cli.run(args, System::getenv);
            stdout.flush();
            System.exit(code);
            return;
        }
        if (args.length == 0) {
            Setup.Self self = Setup.Self.running();
            stdout.println(usage(self != null && self.launcher() != null));
            return;
        }
        Options options;
        try {
            options = Options.parse(args, System::getenv);
        } catch (UsageException e) {
            // Nothing is started for a command line that was not understood.
            System.err.println(e.getMessage());
            System.err.println();
            System.err.println(USAGE);
            System.exit(2);
            return;
        }
        // Where the server listens: the user's own port and no other, or the list that every part knows.
        List<Integer> firsts = Ports.firsts(options.port(), options.portChosen());
        int port = options.port();
        Path tokenFile = options.tokenFile();
        String extensionOrigin = options.extensionOrigin();

        if (options.help()) {
            Setup.Self self = Setup.Self.running();
            stdout.println(usage(self != null && self.launcher() != null));
            return;
        }
        if (options.setup() != null) {
            // On the user's own command: the skill goes into their home, and the rest is said. Nothing is started.
            Setup.Self self = Setup.Self.running();
            if (self == null) {
                System.err.println("Setup tells an agent about this server's jar, and this server does not run from one. "
                        + "Run it from the download, or build the server first.");
                System.exit(1);
                return;
            }
            Skills.Result skill = Skills.install(options.setup(), Path.of(System.getProperty("user.home")), options.replace());
            stdout.println(Setup.says(skill, self));
            if (!skill.ok()) {
                System.exit(1);
            }
            return;
        }
        if (options.installSkill() != null) {
            // Into the user's own home, on the user's own command, and nothing is started for it.
            Skills.Result result = Skills.install(options.installSkill(), Path.of(System.getProperty("user.home")), options.replace());
            stdout.println(result.says());
            if (!result.ok()) {
                System.exit(1);
            }
            return;
        }
        if (options.rotateToken()) {
            // Printed only on explicit request, for pasting into the extension popup. Never logged.
            stdout.println("New pairing token: " + Pairing.rotateToken(tokenFile));
            stdout.println("Running servers stop accepting the old token. Pair the extension again.");
            return;
        }
        Path agentKeys = AgentKeys.folder(tokenFile);
        if (options.revokeAgent() != null) {
            // The user's own command. The agent's key is gone at once; a server that runs refuses its next command.
            AgentKeys.revoke(agentKeys, options.revokeAgent());
            stdout.println("Agent \"" + options.revokeAgent() + "\" is revoked: its key is deleted, and its commands answer "
                    + "AGENT_REVOKED from now on.");
            stdout.println("Tabs it had stay listed in the extension's popup until you revoke them there; no agent can use them.");
            stdout.println("To allow it again: --allow-agent " + options.revokeAgent() + ". It is a new agent then, with no tab.");
            return;
        }
        if (options.allowAgent() != null) {
            boolean was = AgentKeys.allow(agentKeys, options.allowAgent());
            stdout.println(was
                    ? "Agent \"" + options.allowAgent() + "\" is allowed again. It gets a new key at its next command: a new agent, with no tab."
                    : "Agent \"" + options.allowAgent() + "\" was not revoked.");
            return;
        }
        if (options.listAgents()) {
            java.util.List<String> known = AgentKeys.list(agentKeys);
            stdout.println(known.isEmpty() ? "No agent has a key yet. An agent gets one with its first command, by its --agent <name>."
                    : String.join(System.lineSeparator(), known));
            return;
        }
        String token = Pairing.loadOrCreateToken(tokenFile);
        if (options.showToken()) {
            stdout.println("Pairing token: " + token);
            stdout.println("Port:          " + port);
            return;
        }

        Supplier<String> tokens = Pairing.tokenSource(tokenFile, token);
        // One list of blocked sites for the server, read again when its file changes.
        Agent.Settings settings = new Agent.Settings(port, tokens, extensionOrigin, BlockedSites.source(options.settings()), agentKeys);
        // The same end for Ctrl+C, a signal to stop, and Stop in the window.
        Runtime.getRuntime().addShutdownHook(new Thread(Main::stop, "tabgoblin-shutdown"));

        if (options.hub()) {
            serveAll(settings, options, firsts);
            return;
        }
        String downloadsProgram = System.getProperty(DOWNLOADS_PROGRAM);
        if (wantsWindow(options.panel(), downloadsProgram)) {
            // A person asked for the server's window. There is one server: its window is brought up,
            // and the server is started first if none runs. Nothing else is started here.
            if (!byDoubleClick(inTerminal(), downloadsProgram)) {
                System.exit(showWindow(settings, options, firsts, stdout, System.err) ? 0 : 1);
                return;
            }
            // The download's program, started by a double-click: there is no console to say in why
            // the window did not come, so it is said in a window.
            var problems = new java.io.ByteArrayOutputStream();
            boolean shown = showWindow(settings, options, firsts, new PrintStream(java.io.OutputStream.nullOutputStream()),
                    new PrintStream(problems, true, java.nio.charset.StandardCharsets.UTF_8));
            if (!shown) {
                Panel.tell("The server's window could not be opened", problems.toString(java.nio.charset.StandardCharsets.UTF_8).strip());
            }
            System.exit(shown ? 0 : 1);
            return;
        }
        // Options without a command, and nothing of the user's to do: as an agent's program that
        // still starts this jar as an MCP server would. There is no such server; an agent runs commands.
        System.err.println(NOTHING_ASKED);
        System.err.println();
        System.err.println(USAGE);
        System.exit(2);
    }

    /** What is said to a start that names no command and asks for nothing of the user's. */
    static final String NOTHING_ASKED = "TabGoblin: no command. An agent runs one command for each tool, such as "
            + "\"tabgoblin status --agent <name>\". TabGoblin has no MCP server to start.";

    /**
     * The link of one command of the command line, to the one server, which is started if none
     * runs. No server of its own stands in for one that cannot be had.
     */
    private static Link commandLink(java.io.InputStream in, java.io.OutputStream out, Options options) throws java.io.IOException {
        Path tokenFile = options.tokenFile();
        Supplier<String> tokens = Pairing.tokenSource(tokenFile, Pairing.loadOrCreateToken(tokenFile));
        List<Integer> serverPorts = Ports.firsts(options.port(), options.portChosen());
        return new Link(in, out, System.err, tokens, serverPorts, options.panel(), options.quiet(),
                () -> startServer(options, false), options.agent(), AgentKeys.folder(tokenFile));
    }

    /**
     * The one server: every agent's process connects to it. It runs until the user stops it or its
     * last agent has gone.
     */
    private static void serveAll(Agent.Settings configured, Options options, List<Integer> firsts) {
        // The window may be asked for at any time: the log is kept from the first line on.
        Log.keep(Panel.LOG_LINES);
        Hub hub = openWhereThePortsAre(configured, firsts, options.standing());
        if (hub == null) {
            return;
        }
        // The token and the settings file are the same whichever port the server is on.
        Agent.Settings settings = configured;
        RUNNING.add(hub::close);
        hub.commandIdle(options.commandIdleMs());
        hub.whenEmpty(Main::end);
        WindowOnce window = new WindowOnce(() -> showPanel(() -> PanelModel.of(
                hub.agents().stream().map(agent -> PanelModel.facts(agent.bridge(), agent.startupProblem())).toList(),
                hub.port(), version(), hub.held(), Log.recent(), java.time.ZoneId.systemDefault(),
                settings.blocked().get(), options.settings().toAbsolutePath().toString()),
                command -> carryOut(command, hub::setHeld, settings.token(), Panel::copySecret,
                        () -> BlockedSites.edit(options.settings())), Panel::possible), Panel::raise);
        hub.window(window::show, () -> window.made() && Panel.onScreen());
        if (options.panel()) {
            hub.showWindow();
        }
        hub.serve();
    }

    /**
     * Opens the one server on the first of the ports that the system gives out, or says null: there is a
     * server already, and one is enough, or no port is given out, and no server can be had here.
     */
    static Hub openWhereThePortsAre(Agent.Settings configured, List<Integer> firsts, boolean standing) {
        return openWhereThePortsAre(configured, firsts, standing, Ports::usable);
    }

    /** @param usable whether the system gives out a port */
    static Hub openWhereThePortsAre(Agent.Settings configured, List<Integer> firsts, boolean standing,
            java.util.function.IntPredicate usable) {
        for (int first : firsts) {
            if (!usable.test(first)) {
                // The system keeps this port back: nothing could listen there. The next one of the list.
                Log.warn("port kept back by the system port=" + first);
                continue;
            }
            try {
                return Hub.open(configured.withPort(first), standing);
            } catch (java.io.IOException e) {
                // The port is taken: there is a server already.
                return null;
            }
        }
        return null;
    }

    /**
     * A person asked for the server's window in a terminal. If the server runs, it is asked to
     * bring its window up; if not, it is started for the user, with its window, and stays until
     * the user stops it. Says whether the window is up.
     */
    private static boolean showWindow(Agent.Settings settings, Options options, List<Integer> serverPorts, PrintStream said,
            PrintStream problems) {
        Link asker = new Link(java.io.InputStream.nullInputStream(), java.io.OutputStream.nullOutputStream(), problems,
                settings.token(), serverPorts, true, false, () -> { }, null, null);
        try {
            if (asker.show()) {
                said.println("The TabGoblin server is running; its window is open now. "
                        + "It keeps running until you press Stop server in that window.");
                return true;
            }
            startServer(options, true);
            long until = System.currentTimeMillis() + 20_000;
            while (System.currentTimeMillis() < until) {
                Thread.sleep(200);
                if (showWindowOnce(asker)) {
                    said.println("""
                            TabGoblin server started; its window is open.
                            It keeps running until you press Stop server in that window.
                            Your agents connect to it by themselves and appear there.""");
                    return true;
                }
            }
            problems.println("The TabGoblin server did not start within 20 seconds.");
        } catch (Link.Refused e) {
            problems.println("Port " + settings.port() + " on 127.0.0.1 is held by something that is not this "
                    + "TabGoblin server (" + e.getMessage() + ").");
        } catch (java.net.SocketTimeoutException e) {
            // Only the first look gets here: something took the connection and said nothing, another
            // program or a server that hangs. Later looks wait for the server this process started.
            problems.println("Port " + settings.port() + " on 127.0.0.1 is held by something that does not answer. "
                    + "If it is a TabGoblin server that hangs, end its process (javaw or java) and try again.");
        } catch (java.io.IOException e) {
            problems.println("The TabGoblin server could not be started: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return false;
    }

    /**
     * One more look for the server this process just started. It holds its port before it answers
     * (its window opens first, and a first start of the window can take seconds), so a look that
     * times out means it is not up yet, not that something hangs on the port.
     */
    private static boolean showWindowOnce(Link asker) throws java.io.IOException, Link.Refused {
        try {
            return asker.show();
        } catch (java.net.SocketTimeoutException e) {
            return false;
        }
    }

    /**
     * Starts the one server as a process of its own. It is not this process's to end: it outlives
     * the agent whose process happened to start it, and serves the agents that come after.
     *
     * @param forTheUser the user ran the command for the window: the server shows it and stays without an agent
     */
    static void startServer(Options options, boolean forTheUser) throws java.io.IOException {
        List<String> command = new ArrayList<>();
        command.add(launcher());
        String classPath = java.util.Arrays.stream(System.getProperty("java.class.path", "").split(java.io.File.pathSeparator))
                .filter(entry -> !entry.isEmpty())
                .map(entry -> Path.of(entry).toAbsolutePath().toString())
                .collect(java.util.stream.Collectors.joining(java.io.File.pathSeparator));
        if (classPath.endsWith(".jar") && !classPath.contains(java.io.File.pathSeparator)) {
            command.add("-jar");
            command.add(classPath);
        } else {
            command.add("-cp");
            command.add(classPath);
            command.add(Main.class.getName());
        }
        command.add("--hub");
        if (forTheUser) {
            command.add("--standing");
            command.add("--panel");
        }
        if (options.portChosen()) {
            // Only the user's own port is handed on: without one the server finds its port itself.
            command.add("--port");
            command.add(String.valueOf(options.port()));
        }
        command.add("--token-file");
        command.add(options.tokenFile().toAbsolutePath().toString());
        command.add("--extension-origin");
        command.add(options.extensionOrigin());
        command.add("--settings");
        command.add(options.settings().toAbsolutePath().toString());
        // Nothing of it goes to this process's input or output: those are the agent's.
        new ProcessBuilder(command)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
                .getOutputStream().close();
    }

    /** The folder in a download's runtime that holds JavaFX's native files; {@code release/bundle.sh} puts them there. */
    static final String NATIVE_FILES = "tabgoblin-javafx";

    /**
     * Has JavaFX take its native files from the download, where a download has them. JavaFX looks
     * for its native files in the folder that {@code javafx.cachedir} names, and takes each that is
     * there and the same as its own, writing nothing. Without that it unpacks them from the jar into
     * {@code .openjfx} in the home folder and loads them from there, and a virus scanner on Windows
     * took that for a program that drops code into the user's profile and runs it. Run from a jar
     * outside a download, or where the property is set already, nothing changes.
     */
    static void nativeFilesFromDownload() {
        if (System.getProperty("javafx.cachedir") == null) {
            Path folder = nativeFiles(Path.of(System.getProperty("java.home")), java.nio.file.Files::isDirectory);
            if (folder != null) {
                System.setProperty("javafx.cachedir", folder.toString());
            }
        }
    }

    /** The folder of JavaFX's native files in the Java at {@code home}, or null where that Java has none, as every Java but a download's. */
    static Path nativeFiles(Path home, java.util.function.Predicate<Path> isDirectory) {
        Path folder = home.resolve(NATIVE_FILES);
        return isDirectory.test(folder) ? folder : null;
    }

    /** The Java this process runs on. On Windows the launcher without a console: the server has no terminal, and none is to open for it. */
    private static String launcher() {
        Path home = Path.of(System.getProperty("java.home"));
        return launcher(ProcessHandle.current().info().command().map(Path::of).orElse(home.resolve("bin").resolve("java")),
                home, java.nio.file.Files::isRegularFile).toString();
    }

    /**
     * The Java program the one server is started with: the one this process runs on, without a
     * console where there is such a one. This process may have been started by a program that is
     * not Java's own, which is the download's program with the icon: it takes none of Java's
     * arguments, so the server is started with the Java it runs on.
     *
     * @param running the program of this process
     * @param home    the folder of the Java this process runs on
     */
    static Path launcher(Path running, Path home, java.util.function.Predicate<Path> isFile) {
        String name = running.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        Path windowless = running.resolveSibling("javaw.exe");
        if (name.equals("java.exe") && isFile.test(windowless)) {
            return windowless;
        }
        if (List.of("java", "java.exe", "javaw.exe").contains(name)) {
            return running;
        }
        Path bin = home.resolve("bin");
        return java.util.stream.Stream.of("javaw.exe", "java.exe", "java").map(bin::resolve).filter(isFile).findFirst().orElse(running);
    }

    /**
     * The server's window: made on the first request, and brought up on each one after. Where it
     * was not made (no display, or the window system failed), a request does nothing: JavaFX is
     * not started again where it could not be. One request at a time, so that one that comes while
     * the window is being made is told that it is there.
     */
    static final class WindowOnce {
        private final BooleanSupplier open;
        private final Runnable raise;
        private boolean asked;
        private volatile boolean made;

        /**
         * @param open  makes the window, and says whether it was made
         * @param raise brings a window that was made up again
         */
        WindowOnce(BooleanSupplier open, Runnable raise) {
            this.open = open;
            this.raise = raise;
        }

        synchronized void show() {
            if (!asked) {
                asked = true;
                made = open.getAsBoolean();
            } else if (made) {
                raise.run();
            }
        }

        /** Whether the window was made: then it is there, on the screen or hidden. */
        boolean made() {
            return made;
        }
    }

    /**
     * Shows the server's panel, if a window can be shown here. A server never fails for want of
     * its panel: without a display, or if the window cannot be made, it says so in the log and
     * runs as it does without it. Returns whether the panel was opened.
     */
    static boolean showPanel(Supplier<PanelModel> model, Consumer<Panel.Command> commands, BooleanSupplier possible) {
        try {
            if (!possible.getAsBoolean()) {
                Log.warn("panel not shown reason=no_display");
                return false;
            }
            Panel.open(model, commands);
            Log.info("panel shown");
            return true;
        } catch (RuntimeException | LinkageError e) {
            Log.warn("panel not shown reason=" + e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * What a command from the panel does.
     *
     * @param hold      switches the connection to the browser off (true) or on, for every agent of the server
     * @param token     the pairing token as it is now; asked only when the user wants it copied
     * @param clipboard where a copied token goes. The token goes nowhere else: not into the log,
     *                  and not into what the panel shows
     * @param edit      opens the settings file in an editor, and says whether one was started
     */
    static void carryOut(Panel.Command command, Consumer<Boolean> hold, Supplier<String> token, Consumer<String> clipboard,
            BooleanSupplier edit) {
        switch (command) {
            case Panel.Command.Connection connection -> hold.accept(!connection.on());
            case Panel.Command.CopyToken copy -> {
                clipboard.accept(token.get());
                Log.info("pairing token copied to the clipboard in the panel");
            }
            case Panel.Command.EditSettings settings -> {
                // The file's place is not written into the log: it is under the mouse on the button.
                if (edit.getAsBoolean()) {
                    Log.info("settings file opened in an editor on the user's word in the panel");
                } else {
                    Log.warn("settings file not opened: no editor could be started. Its place shows when the mouse rests on Edit");
                }
            }
            case Panel.Command.Stop stop -> {
                // A token that is still on the clipboard does not outlive the server it was copied from.
                Panel.forgetSecret();
                Log.info("stopping on the user's word in the panel");
                end();
            }
            // At once, and without the order of an ending: that is what it is for.
            case Panel.Command.Kill kill -> {
                // The last line of this server: nothing is ended in order after it.
                Log.warn("ending at once on the user's word in the panel");
                Runtime.getRuntime().halt(1);
            }
        }
    }

    /** The version the build wrote down, so that it is stated in one place: the build file. */
    static String version() {
        try (java.io.InputStream in = Main.class.getResourceAsStream("/tabgoblin/build.properties")) {
            java.util.Properties build = new java.util.Properties();
            if (in != null) {
                build.load(in);
            }
            String version = build.getProperty("version", "").trim();
            // Unfilled when the classes are run without the build having processed the resources.
            return version.isEmpty() || version.startsWith("${") ? "0.0.0-unbuilt" : version;
        } catch (java.io.IOException e) {
            return "0.0.0-unbuilt";
        }
    }

    /**
     * The help. A download has a command of its own, and no Java on the path as a rule: its user is
     * told that the command stands for what the lines below begin with.
     *
     * @param download the server runs from a download, which has the command "tabgoblin" beside the jar
     */
    static String usage(boolean download) {
        if (!download) {
            return USAGE;
        }
        String title = USAGE.substring(0, USAGE.indexOf('\n'));
        return title + "\n\nIn this folder the command is tabgoblin: it stands for \"java -jar tabgoblin.jar\" below."
                + USAGE.substring(title.length());
    }

    private static final String USAGE = """
            TabGoblin (tabgoblin)

            Commands you run yourself:
              java -jar tabgoblin.jar --panel          open the server's window (starts the server if it is not running)
              java -jar tabgoblin.jar --show-token     print the pairing token for the extension popup
              java -jar tabgoblin.jar --rotate-token   replace the pairing token (pair the extension again)
              java -jar tabgoblin.jar --setup <agent>  set TabGoblin up for an agent: claude-code, codex or copilot.
                                                                 It installs the skill and prints the command the agent
                                                                 runs in its terminal, the extension's folder, and how
                                                                 to pair. Nothing is registered with the agent
              java -jar tabgoblin.jar --install-skill <agent>
                                                                 put the skill that tells an agent how to run the commands
                                                                 where that agent looks for skills: claude-code, codex or copilot
              java -jar tabgoblin.jar --list-agents    the agents that have a key of their own, each with its id
              java -jar tabgoblin.jar --revoke-agent <name>
                                                                 take one agent's key away: its commands answer AGENT_REVOKED,
                                                                 the other agents and the pairing stay as they are
              java -jar tabgoblin.jar --allow-agent <name>
                                                                 allow a revoked agent again, as a new agent with no tab
              java -jar tabgoblin.jar --help           this text

            What an agent runs in its terminal (each command is a tool, with the same rules for every agent):
              java -jar tabgoblin.jar tools --json     every command, its description and its arguments
              java -jar tabgoblin.jar status --agent <name>
              java -jar tabgoblin.jar click --agent <name> --session s1 --ref 12
                                                                 a command prints one JSON object. Exit code 0: done;
                                                                 1: the tool refused or failed; 2: not understood;
                                                                 3: no server; 4: sent, and the outcome is unknown

            Agents: --agent <name> gives an agent a key of its own, kept in the folder agents beside the pairing
            token. By it the agent is the same agent at every command, and has its tabs again after a restart.

            There is one server for all your agents. The first command that needs it starts it. It keeps an
            agent for ten minutes after its last command, so that the next one finds the browser connected
            (TABGOBLIN_COMMAND_IDLE_SECONDS, set where the server starts, changes that), and ends by itself
            when no agent is left. To stop it yourself, press Stop server in its window.

            Pairing: paste the pairing token into the extension's popup, once: --show-token prints it, and
            Copy in the server's window copies it. When the browser comes with a token that is not the
            server's, as after --rotate-token, the window comes up by itself the next time an agent needs
            the browser.

            Blocked sites: sites that no agent may work on are named in the settings file, one line:
              blocked.sites = example.org, intranet.example
            A domain blocks itself and its subdomains. The file is tabgoblin.properties, beside the pairing token;
            Edit in the server's window opens it. A change is in force as soon as the file is saved.

            Options:  --port <port, default 47821>   --token-file <path>   --extension-origin <origin>
                      --agent <name>  who the agent of a command is (or TABGOBLIN_AGENT)
                      --panel, --no-panel  with a command: the server's window from the start, or never by itself
                      --settings <path of the settings file>
                      --replace  with --setup or --install-skill: overwrite a skill that is there and is not this one""";


    private static boolean inTerminal() {
        java.io.Console console = System.console();
        // A console is returned even when input is a pipe; it says which it is.
        return console != null && console.isTerminal();
    }

    /**
     * The property that the program with the icon in the Windows download sets: the JDK's packaging
     * tool makes that program, and it says its own path there. No agent starts it: an agent is told
     * the Java and the jar.
     */
    static final String DOWNLOADS_PROGRAM = "jpackage.app-path";

    /**
     * Whether a person started this process by a double-click on the download's program, which has
     * no console to say anything in: what goes wrong is then said in a window of its own.
     */
    static boolean byDoubleClick(boolean terminal, String downloadsProgram) {
        return !terminal && downloadsProgram != null && !downloadsProgram.isBlank();
    }

    /**
     * Whether the server's window is asked for: with {@code --panel}, or by the download's program,
     * which is there for nothing else. The packaging tool gives that program {@code --panel} only as
     * a default, which any argument of its own replaces: a shortcut with {@code --port} still means
     * the window.
     */
    static boolean wantsWindow(boolean panel, String downloadsProgram) {
        return panel || (downloadsProgram != null && !downloadsProgram.isBlank());
    }

    /** What is running and has to be ended in order: the server with its agents. */
    private static final List<Runnable> RUNNING = new java.util.concurrent.CopyOnWriteArrayList<>();
    private static final java.util.concurrent.atomic.AtomicBoolean STOPPED = new java.util.concurrent.atomic.AtomicBoolean();
    /** How long ending in order may take before the process ends anyway. */
    private static final long STOP_WITHIN_MS = 2000;

    /**
     * Ends what is running, once and in order: each agent's commands first, so that nothing new is
     * taken on, then its part of the connection, which tells the extension that it is going away
     * instead of leaving it to find the connection gone.
     */
    private static void stop() {
        if (!STOPPED.compareAndSet(false, true)) {
            return;
        }
        for (Runnable close : RUNNING) {
            try {
                close.run();
            } catch (RuntimeException e) {
                // ending anyway
            }
        }
    }

    /** Ends the server in order and exits: when its last agent has gone, and for Stop in the panel. */
    static void end() {
        Daemons.start("tabgoblin-exit", () -> {
            Thread stopping = Daemons.start("tabgoblin-stop", Main::stop);
            try {
                stopping.join(STOP_WITHIN_MS);
            } catch (InterruptedException ignored) {
                // exiting anyway
            }
            System.exit(0);
        });
    }

    /** A command line that cannot be carried out. The message says why. */
    static final class UsageException extends Exception {
        private static final long serialVersionUID = 1L;

        UsageException(String message) {
            super(message);
        }
    }

    /** What the command line and the environment ask for. */
    record Options(boolean help, boolean showToken, boolean rotateToken, int port, Path tokenFile, String extensionOrigin,
            boolean panel, boolean hub, boolean standing, Path settings, Skills.Agent installSkill, boolean replace, boolean quiet,
            Skills.Agent setup, String agent, String revokeAgent, String allowAgent, boolean listAgents, boolean portChosen,
            long commandIdleMs) {

        /**
         * Reads the command line strictly: a mistyped option must not start a server, which then
         * sits there waiting for a client. Each setting is the option, else the environment
         * variable, else the default.
         */
        static Options parse(String[] args, java.util.function.UnaryOperator<String> environment) throws UsageException {
            boolean help = false;
            boolean showToken = false;
            boolean rotateToken = false;
            String port = null;
            String tokenFile = null;
            String origin = null;
            String settings = null;
            String skill = null;
            String setUp = null;
            boolean replace = false;
            boolean panel = false;
            boolean noPanel = false;
            boolean hub = false;
            boolean standing = false;
            String agent = null;
            String revokeAgent = null;
            String allowAgent = null;
            boolean listAgents = false;
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                switch (arg) {
                    case "--help", "-h" -> help = true;
                    case "--show-token" -> showToken = true;
                    case "--rotate-token" -> rotateToken = true;
                    case "--panel" -> panel = true;
                    case "--no-panel" -> noPanel = true;
                    case "--replace" -> replace = true;
                    // The two that this program gives itself when it starts the one server: not for a command line.
                    case "--hub" -> hub = true;
                    case "--standing" -> standing = true;
                    case "--list-agents" -> listAgents = true;
                    case "--port", "--token-file", "--extension-origin", "--settings", "--install-skill", "--setup",
                            "--agent", "--revoke-agent", "--allow-agent" -> {
                        if (i + 1 >= args.length || args[i + 1].startsWith("--")) {
                            throw new UsageException(arg + " needs a value.");
                        }
                        String value = args[++i];
                        if (arg.equals("--port")) {
                            port = value;
                        } else if (arg.equals("--token-file")) {
                            tokenFile = value;
                        } else if (arg.equals("--settings")) {
                            settings = value;
                        } else if (arg.equals("--install-skill")) {
                            skill = value;
                        } else if (arg.equals("--setup")) {
                            setUp = value;
                        } else if (arg.equals("--agent")) {
                            agent = value;
                        } else if (arg.equals("--revoke-agent")) {
                            revokeAgent = value;
                        } else if (arg.equals("--allow-agent")) {
                            allowAgent = value;
                        } else {
                            origin = value;
                        }
                    }
                    default -> throw new UsageException("Unknown option: " + arg);
                }
            }
            String ownPort = firstSet(port, environment.apply("TABGOBLIN_PORT"), null);
            String portText = ownPort == null ? String.valueOf(DEFAULT_PORT) : ownPort;
            int number;
            try {
                number = Integer.parseInt(portText.trim());
            } catch (NumberFormatException e) {
                throw new UsageException("The port must be a number, not \"" + portText + "\".");
            }
            int highest = 65535;
            if (number < 1 || number > highest) {
                throw new UsageException("The port must be between 1 and " + highest + ", not " + number + ".");
            }
            Skills.Agent installSkill = skill == null ? null : Skills.Agent.named(skill);
            if (skill != null && installSkill == null) {
                throw new UsageException("There is no skill for \"" + skill + "\". There is one for each of: " + Skills.Agent.names() + ".");
            }
            Skills.Agent setup = setUp == null ? null : Skills.Agent.named(setUp);
            if (setUp != null && setup == null) {
                throw new UsageException("There is no setup for \"" + setUp + "\". There is one for each of: " + Skills.Agent.names() + ".");
            }
            if (setup != null && installSkill != null) {
                throw new UsageException("--setup installs the skill as well: leave --install-skill out.");
            }
            if (replace && installSkill == null && setup == null) {
                throw new UsageException("--replace goes with --setup or --install-skill.");
            }
            if (panel && noPanel) {
                throw new UsageException("--panel and --no-panel exclude each other.");
            }
            // The window: there from the start (--panel, or the variable on), never by itself
            // (--no-panel, or the variable off), or by itself when the browser has to be paired (neither).
            String variable = environment.apply("TABGOBLIN_PANEL");
            boolean named = panel || noPanel;
            boolean fromStart = panel || (!named && switchedOn("TABGOBLIN_PANEL", variable));
            boolean quiet = noPanel || (!named && variable != null && !variable.isBlank() && !switchedOn("TABGOBLIN_PANEL", variable));
            Path token = Path.of(firstSet(tokenFile, environment.apply("TABGOBLIN_TOKEN_FILE"), Pairing.defaultTokenFile().toString()));
            // The settings are beside the token that is in use, unless they are named: a server with a token
            // of its own does not read the list of another.
            String list = firstSet(settings, environment.apply("TABGOBLIN_SETTINGS"), "");
            String fromEnvironment = environment.apply("TABGOBLIN_AGENT");
            // Named on the command line it has to be a name; an empty variable names none.
            String agentLabel = agent != null ? agentLabel("--agent", agent)
                    : fromEnvironment == null || fromEnvironment.isBlank() ? null : agentLabel("TABGOBLIN_AGENT", fromEnvironment);
            return new Options(help, showToken, rotateToken, number, token,
                    firstSet(origin, environment.apply("TABGOBLIN_EXTENSION_ORIGIN"), DEFAULT_EXTENSION_ORIGIN),
                    fromStart, hub, standing,
                    list.isEmpty() ? BlockedSites.beside(token) : Path.of(list), installSkill, replace, quiet, setup,
                    agentLabel, revokeAgent == null ? null : agentLabel("--revoke-agent", revokeAgent),
                    allowAgent == null ? null : agentLabel("--allow-agent", allowAgent), listAgents, ownPort != null,
                    commandIdle(environment.apply("TABGOBLIN_COMMAND_IDLE_SECONDS")));
        }

        /** How long the server keeps an agent that comes by commands after its last one: the variable, in seconds, or ten minutes. */
        private static long commandIdle(String seconds) throws UsageException {
            if (seconds == null || seconds.isBlank()) {
                return Hub.COMMAND_IDLE_MS;
            }
            try {
                long given = Long.parseLong(seconds.trim());
                if (given >= 1 && given <= 86_400) {
                    return given * 1000;
                }
            } catch (NumberFormatException e) {
                // said below
            }
            throw new UsageException("TABGOBLIN_COMMAND_IDLE_SECONDS must be a number of seconds between 1 and 86400, not \"" + seconds + "\".");
        }

        /** A label for an agent's key, or the reason it is none. */
        private static String agentLabel(String option, String given) throws UsageException {
            String label = AgentKeys.label(given);
            if (label == null) {
                throw new UsageException(option + " takes a short name of letters, digits, dot, dash or underscore, such as "
                        + "claude-code, not \"" + given + "\".");
            }
            return label;
        }

        /** A switch in the environment: 1, true, yes or on for on; 0, false, no, off or nothing for off. */
        private static boolean switchedOn(String name, String value) throws UsageException {
            if (value == null || value.isBlank()) {
                return false;
            }
            return switch (value.trim().toLowerCase(java.util.Locale.ROOT)) {
                case "1", "true", "yes", "on" -> true;
                case "0", "false", "no", "off" -> false;
                default -> throw new UsageException(name + " must be 1 or 0, not \"" + value + "\".");
            };
        }

        private static String firstSet(String option, String variable, String fallback) {
            if (option != null) {
                return option;
            }
            return variable == null || variable.isBlank() ? fallback : variable;
        }
    }
}
