package tabgoblin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static tabgoblin.TestSupport.await;
import static tabgoblin.TestSupport.freePort;
import static tabgoblin.TestSupport.serving;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * One server for all agents, on one port: the process of each command connects to it there,
 * proves that it knows the pairing token and its agent's key, and each agent has its own id,
 * sessions and tools there, kept between its commands. And what happens when the server ends:
 * stopped by the user, left by its last agent, or gone.
 */
class HubTest {

    static final String TOKEN = WebSocketBridgeTest.TOKEN;
    static final ObjectMapper JSON = new ObjectMapper();

    private final List<Hub> hubs = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final List<Client> clients = new java.util.concurrent.CopyOnWriteArrayList<>();

    @AfterEach
    void endEverything() {
        clients.forEach(Client::leave);
        hubs.forEach(Hub::drop);
    }

    private Hub hub(int port, boolean standing) throws IOException {
        return hub(port, standing, null);
    }

    /** A server that tells agents apart by the keys in this folder. */
    private Hub hub(int port, boolean standing, java.nio.file.Path agentKeys) throws IOException {
        Hub hub = Hub.open(new Agent.Settings(port, () -> TOKEN, FakeExtension.ORIGIN, () -> BlockedSites.Rule.NONE, agentKeys), standing);
        hubs.add(hub);
        return serving(hub);
    }

    /** The process of one command: it writes the command's message into the link and reads what comes back. */
    private final class Client {
        final PipedOutputStream toLink = new PipedOutputStream();
        final BlockingQueue<JsonNode> received = new LinkedBlockingQueue<>();
        final ByteArrayOutputStream log = new ByteArrayOutputStream();
        final AtomicInteger starts = new AtomicInteger();
        final Link link;
        final CompletableFuture<Link.End> ended = new CompletableFuture<>();

        Client(int port, String token, Link.Starter starter) throws IOException {
            this(port, token, starter, null, null);
        }

        /** A command that names its agent: it has the key of that label in the folder. */
        Client(int port, String token, Link.Starter starter, String agent, java.nio.file.Path agentKeys) throws IOException {
            PipedInputStream linkIn = new PipedInputStream(toLink, 1 << 16);
            PipedOutputStream linkOut = new PipedOutputStream();
            BufferedReader fromLink = new BufferedReader(new InputStreamReader(new PipedInputStream(linkOut, 1 << 16), StandardCharsets.UTF_8));
            link = new Link(linkIn, linkOut, new PrintStream(log, true, StandardCharsets.UTF_8), () -> token, port, false, false, () -> {
                starts.incrementAndGet();
                starter.start();
            }, agent, agentKeys);
            Thread reading = new Thread(() -> {
                try {
                    String line;
                    while ((line = fromLink.readLine()) != null) {
                        received.add(JSON.readTree(line));
                    }
                } catch (IOException | RuntimeException e) {
                    // the link is gone
                }
            }, "test-client-reader");
            reading.setDaemon(true);
            reading.start();
            clients.add(this);
        }

        /** Connects, and passes messages from then on. */
        boolean connect() {
            if (!link.connect()) {
                return false;
            }
            Thread running = new Thread(() -> ended.complete(link.run()), "test-link");
            running.setDaemon(true);
            running.start();
            return true;
        }

        void send(String message) throws IOException {
            toLink.write((message + "\n").getBytes(StandardCharsets.UTF_8));
            toLink.flush();
        }

        /** The command's one call. */
        void call(String tool, String arguments) throws IOException {
            send("{\"type\":\"" + Commands.CALL + "\",\"tool\":\"" + tool + "\",\"arguments\":" + arguments + "}");
        }

        /** The server's answer to the call. */
        JsonNode answer() throws InterruptedException {
            JsonNode msg = received.poll(8, TimeUnit.SECONDS);
            if (msg == null) {
                throw new AssertionError("no answer; this process's log:\n" + log());
            }
            return msg;
        }

        String log() {
            return log.toString(StandardCharsets.UTF_8);
        }

        void leave() {
            try {
                toLink.close();
            } catch (IOException e) {
                // gone anyway
            }
        }
    }

    /** One command, from its start to its end: what its tool answered, as text. */
    private String command(int port, String agent, java.nio.file.Path keys, String tool) throws Exception {
        Client client = new Client(port, TOKEN, () -> { }, agent, keys);
        assertTrue(client.connect(), client.log());
        client.call(tool, "{}");
        JsonNode answer = client.answer();
        client.leave();
        assertEquals(Link.End.AGENT_LEFT, client.ended.get(5, TimeUnit.SECONDS));
        return answer.path("text").asString("");
    }

    @Test
    void aCommandsProcessConnectsToTheServerAndItsToolWorksThroughIt(@org.junit.jupiter.api.io.TempDir java.nio.file.Path keys)
            throws Exception {
        int port = freePort();
        Hub hub = hub(port, false, keys);
        Client client = new Client(port, TOKEN, () -> { }, "ide", keys);
        assertTrue(client.connect());
        assertEquals(0, client.starts.get(), "the server was there: none was started");
        await(() -> hub.agents().size() == 1, "the agent to be with the server");
        Agent agent = hub.agents().get(0);
        assertEquals("ide (command line)", agent.bridge().clientName());
        assertEquals(port, agent.bridge().getPort(), "the agent is on the server's port");

        FakeExtension ext = FakeExtension.paired(port, TOKEN);
        client.call("browser_status", "{}");
        JsonNode answer = client.answer();
        assertEquals(Commands.RESULT, answer.path("type").asString());
        assertFalse(answer.path("isError").asBoolean());
        String status = answer.path("text").asString();
        assertTrue(status.contains("Extension: connected"), status);
        assertTrue(status.contains("This agent: " + agent.bridge().clientId()), status);
        assertFalse(status.contains(" on port "), "the port is the server's, not the agent's: " + status);
        // The command has its answer and goes; its agent stays for the next one.
        client.leave();
        assertEquals(Link.End.AGENT_LEFT, client.ended.get(5, TimeUnit.SECONDS));
        Thread.sleep(300);
        assertEquals(List.of(agent), hub.agents());
        ext.closeBlocking();
    }

    @Test
    void twoAgentsOfOneServerShareItsConnectionAndEachHasItsOwnSessions(@org.junit.jupiter.api.io.TempDir java.nio.file.Path keys)
            throws Exception {
        int port = freePort();
        Hub hub = hub(port, false, keys);
        Client first = new Client(port, TOKEN, () -> { }, "ide", keys);
        Client second = new Client(port, TOKEN, () -> { }, "cli", keys);
        assertTrue(first.connect());
        await(() -> hub.agents().size() == 1, "the first agent");
        assertTrue(second.connect());
        await(() -> hub.agents().size() == 2, "the second agent");

        Agent one = hub.agents().get(0);
        Agent two = hub.agents().get(1);
        assertEquals(port, one.bridge().getPort());
        assertEquals(port, two.bridge().getPort(), "the one port is every agent's");
        assertNotEquals(one.bridge().clientId(), two.bridge().clientId());

        // The extension is connected to the server once, knows both agents, and tells each its own sessions.
        FakeExtension ext = FakeExtension.paired(port, TOKEN);
        assertEquals(List.of(one.bridge().clientId(), two.bridge().clientId()), ext.agents());
        assertEquals("cli (command line)", ext.nameOf(two.bridge().clientId()));
        ext.sessions(one.bridge().clientId(), JSON.createArrayNode().add(JSON.createObjectNode().put("session", "s1")
                .put("origin", "https://a.example").put("mode", "read").put("state", "active")));
        await(() -> one.bridge().sessions().size() == 1, "the first agent's session");
        assertTrue(two.bridge().sessions().isEmpty(), "an agent is told nothing of another's tabs");
        // A command names its agent, and the answer goes to that agent and to no other.
        ext.responder = cmd -> cmd.path("agent").asString().equals(one.bridge().clientId())
                ? FakeExtension.ok(cmd, JSON.createObjectNode().put("text", "the first agent's page"))
                : FakeExtension.fail(cmd, "NOT_AUTHORIZED", "No tab is authorized for this agent.");
        first.call("browser_snapshot", "{}");
        assertTrue(first.answer().path("text").asString().contains("the first agent's page"));
        second.call("browser_snapshot", "{}");
        assertTrue(second.answer().path("text").asString().contains("Error [NOT_AUTHORIZED]"));
        assertEquals(2, ext.commands.size());

        // A line of the log that is one agent's goes to the log of that agent's command, and to no other's.
        await(() -> second.log().contains("code=NOT_AUTHORIZED"), "the second agent's line in its own log");
        assertFalse(first.log().contains("code=NOT_AUTHORIZED"), first.log());
        assertTrue(first.log().contains("serving client=" + one.bridge().clientId()), first.log());
        assertFalse(first.log().contains(two.bridge().clientId()), "nothing of the other agent: " + first.log());

        // One agent has had no command for a while and is let go: the other works on, and the extension is told who is left.
        hub.commandIdle(200);
        first.leave();
        assertEquals(Link.End.AGENT_LEFT, first.ended.get(5, TimeUnit.SECONDS));
        await(() -> hub.agents().size() == 1, "the first agent to be let go");
        assertEquals(List.of(two), hub.agents(), "the second agent's command still runs: it stays");
        await(() -> ext.agents().equals(List.of(two.bridge().clientId())), "the extension to be told");
        ext.closeBlocking();
    }

    @Test
    void aProcessThatDoesNotKnowTheTokenIsNoAgentAndASeriesOfThemIsShutOut() throws Exception {
        int port = freePort();
        Hub hub = hub(port, false);
        Client stranger = new Client(port, "f".repeat(64), () -> { });
        assertFalse(stranger.connect());
        assertTrue(stranger.log().contains("reason=proof"), stranger.log());
        assertTrue(hub.agents().isEmpty());
        assertEquals(0, stranger.starts.get(), "a server that refuses is not started a second time");

        // Something that is not a link at all: it is given the first message, and nothing after it.
        RawLink raw = new RawLink(port);
        assertTrue(raw.connectBlocking(3, TimeUnit.SECONDS));
        JsonNode hello = JSON.readTree(raw.take());
        assertEquals("hello", hello.path("type").asString());
        assertFalse(hello.has("clientId"), "it says nothing of an agent before the proof");
        raw.send("GET / HTTP/1.1");
        assertNull(raw.take(), "closed without a word");
        // Wrong proofs are counted, and after ten nobody is listened to for a while: not the right one either.
        for (int i = 0; i < 10; i++) {
            assertFalse(new Client(port, "e".repeat(64), () -> { }).connect());
        }
        Client late = new Client(port, TOKEN, () -> { });
        assertFalse(late.connect());
        assertTrue(hub.agents().isEmpty());
    }

    @Test
    void aLinkOfAnotherVersionIsRefusedWithTheReason() throws Exception {
        int port = freePort();
        Hub hub = hub(port, false);
        // A link of before, such as the process an MCP client started: it is told, and no agent is made for it.
        JsonNode refused = attachBy(port, (ask, x) -> ask.put("link", Link.VERSION - 1));
        assertEquals("refused", refused.path("type").asString());
        assertEquals("link_of_another_version", refused.path("reason").asString());
        assertTrue(hub.agents().isEmpty());
    }

    @Test
    void aProgramThatHoldsTheServersPortIsNotTakenForTheServer() throws Exception {
        int port = freePort();
        try (ServerSocket other = new ServerSocket(port, 5, InetAddress.getByAddress(new byte[] {127, 0, 0, 1}))) {
            Thread answering = new Thread(() -> {
                try (Socket socket = other.accept()) {
                    socket.getOutputStream().write("220 some other service ready\r\n".getBytes(StandardCharsets.UTF_8));
                    socket.getOutputStream().flush();
                    Thread.sleep(500);
                } catch (IOException | InterruptedException e) {
                    // the test is over
                }
            }, "test-other-program");
            answering.setDaemon(true);
            answering.start();
            Client client = new Client(port, TOKEN, () -> { });
            // The command then says that there is no server: that is the caller's part, and nothing of the command was sent.
            assertFalse(client.connect());
            assertTrue(client.link.refusal().startsWith("WebSocket connection ended before opening"), client.log());
            assertEquals(0, client.starts.get());
        }
    }

    @Test
    void aPortWhereNobodyListensIsPassedForTheNextOne() throws Exception {
        int nobody = freePort();
        int port = freePort();
        hub(port, false);
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        Link link = new Link(new PipedInputStream(new PipedOutputStream()), java.io.OutputStream.nullOutputStream(),
                new PrintStream(log, true, StandardCharsets.UTF_8), () -> TOKEN, List.of(nobody, port), false, false,
                () -> fail("a server runs on the second port: none is started"), null, null);
        assertTrue(link.connect(), log.toString());
        assertNull(link.refusal());
    }

    /**
     * What the window's command tells apart (Main.showWindow): a port where something takes the
     * connection and says nothing is a timeout; one that turns the upgrade down is not a server.
     */
    @Test
    void askingForTheWindowTellsASilentPortFromOneThatIsNotTheServer() throws Exception {
        for (boolean silent : List.of(true, false)) {
            int port = freePort();
            try (ServerSocket other = new ServerSocket(port, 5, InetAddress.getByAddress(new byte[] {127, 0, 0, 1}))) {
                Thread answering = new Thread(() -> {
                    try (Socket socket = other.accept()) {
                        BufferedReader request = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                        String line;
                        do {
                            line = request.readLine();
                        } while (line != null && !line.isEmpty());
                        if (!silent) {
                            socket.getOutputStream().write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                            socket.getOutputStream().flush();
                        }
                        Thread.sleep(3000);
                    } catch (IOException | InterruptedException e) {
                        // the test is over
                    }
                }, "test-other-program");
                answering.setDaemon(true);
                answering.start();
                Link asker = new Link(java.io.InputStream.nullInputStream(), java.io.OutputStream.nullOutputStream(),
                        new PrintStream(new ByteArrayOutputStream()), () -> TOKEN, port, true, () -> { });
                if (silent) {
                    var timedOut = assertThrows(java.net.SocketTimeoutException.class, asker::show);
                    assertEquals("WebSocket open timed out after 2 seconds", timedOut.getMessage());
                } else {
                    var refused = assertThrows(Link.Refused.class, asker::show);
                    assertTrue(refused.getMessage().startsWith("WebSocket connection ended before opening"), refused.getMessage());
                }
            }
        }
    }

    @Test
    void whereThereIsNoServerOneIsStartedAndTheCommandWaitsForIt() throws Exception {
        int port = freePort();
        Client client = new Client(port, TOKEN, () -> hub(port, false));
        assertTrue(client.connect());
        assertEquals(1, client.starts.get());
        await(() -> hubs.size() == 1 && hubs.get(0).agents().size() == 1, "the command's agent at the server it started");
    }

    @Test
    void whenTheServerIsGoneUnderACommandItsOutcomeIsUnknownAndNothingIsStartedOrSentAgain() throws Exception {
        int port = freePort();
        Hub first = hub(port, false);
        Client client = new Client(port, TOKEN, () -> hub(port, false));
        assertTrue(client.connect());
        await(() -> first.agents().size() == 1, "the agent");
        // A call that the browser does not answer: the command waits for it when the server's process ends.
        FakeExtension silent = FakeExtension.paired(port, TOKEN);
        silent.responder = cmd -> null;
        client.call("browser_click", "{\"ref\":4}");
        await(() -> silent.commands.size() == 1, "the command to reach the browser");

        first.drop();

        assertEquals(Link.End.SERVER_LOST, client.ended.get(5, TimeUnit.SECONDS));
        assertEquals(0, client.starts.get(), "no server is started anew for a command");
        assertEquals(1, hubs.size());
        assertTrue(client.received.isEmpty(), "no answer came: the command says that its outcome is unknown (Cli)");
        assertEquals(1, silent.commands.size(), "nothing was sent to the browser a second time");
    }

    @Test
    void stoppedByTheUserTheServerEndsForEveryCommandAndNoneStartsItAnew() throws Exception {
        int port = freePort();
        Hub hub = hub(port, false);
        Client first = new Client(port, TOKEN, () -> hub(port, false));
        Client second = new Client(port, TOKEN, () -> hub(port, false));
        assertTrue(first.connect());
        assertTrue(second.connect());
        await(() -> hub.agents().size() == 2, "both commands' agents");

        hub.close();

        assertEquals(Link.End.SERVER_STOPPED, first.ended.get(5, TimeUnit.SECONDS));
        assertEquals(Link.End.SERVER_STOPPED, second.ended.get(5, TimeUnit.SECONDS));
        assertEquals(0, first.starts.get() + second.starts.get(), "a stop is no loss to make good");
        assertFalse(hub.open());
        assertEquals(1, hubs.size());
    }

    @Test
    void theServerEndsWhenItsLastAgentHasGoneUnlessTheUserStartedIt(@org.junit.jupiter.api.io.TempDir java.nio.file.Path keys)
            throws Exception {
        int port = freePort();
        Hub hub = hub(port, false, keys);
        hub.emptyFor(300);
        hub.commandIdle(400);
        AtomicInteger ended = new AtomicInteger();
        hub.whenEmpty(ended::incrementAndGet);
        // Before its first agent it waits as well: the command that started it is on its way.
        Client client = new Client(port, TOKEN, () -> { }, "ide", keys);
        assertTrue(client.connect());
        await(() -> hub.agents().size() == 1, "the agent");
        Thread.sleep(800);
        assertEquals(0, ended.get(), "it stays while a command of the agent runs");
        client.leave();
        // The agent is kept a while after its last command, and then let go; then the server ends.
        Thread.sleep(200);
        assertEquals(1, hub.agents().size(), "kept for its next command");
        await(() -> ended.get() == 1, "the server to end after its last agent");

        // One that the user started stays, with no agent, until it is stopped.
        int other = freePort();
        Hub standing = hub(other, true);
        standing.emptyFor(200);
        AtomicInteger never = new AtomicInteger();
        standing.whenEmpty(never::incrementAndGet);
        Thread.sleep(700);
        assertEquals(0, never.get());
        assertTrue(standing.open());
    }

    /**
     * A command's process may be ended at once, without closing anything. The server then finds
     * its connection broken, not ended. That is the command's end all the same, and an agent that
     * has no key goes with it.
     */
    @Test
    void aCommandWhoseProcessIsEndedAtOnceIsGoneForTheServerAsOneThatLeftInOrder() throws Exception {
        int port = freePort();
        Hub hub = hub(port, false);
        hub.emptyFor(300);
        AtomicInteger ended = new AtomicInteger();
        hub.whenEmpty(ended::incrementAndGet);

        // What a link does, by hand, so that the connection can be broken as a killed process breaks it.
        RawLink raw = new RawLink(port);
        assertTrue(raw.connectBlocking(3, TimeUnit.SECONDS));
        String serverNonce = JSON.readTree(raw.take()).path("nonce").asString();
        String nonce = Pairing.randomHex(16);
        raw.send("{\"type\":\"attach\",\"nonce\":\"" + nonce + "\",\"proof\":\""
                + Pairing.linkProof(TOKEN, serverNonce, nonce) + "\",\"link\":" + Link.VERSION + ",\"panel\":false}");
        assertEquals("attached", JSON.readTree(raw.take()).path("type").asString());
        await(() -> hub.agents().size() == 1, "the command's agent to be with the server");

        // Broken, not closed: the other side gets an error where it would have got the end.
        raw.getSocket().setSoLinger(true, 0);
        raw.getSocket().close();

        await(() -> hub.agents().isEmpty(), "the agent to be gone for the server");
        await(() -> ended.get() == 1, "the server to end after its last agent");
    }

    /** A connection of a process to the server, by hand: what a link speaks, without a link. */
    private static final class RawLink extends org.java_websocket.client.WebSocketClient {
        private final java.util.concurrent.BlockingQueue<String> in = new java.util.concurrent.LinkedBlockingQueue<>();

        RawLink(int port) {
            super(java.net.URI.create("ws://127.0.0.1:" + port + ExtensionServer.LINK_PATH), new org.java_websocket.drafts.Draft_6455(),
                    java.util.Map.of(), 2000);
        }

        /** The next message, or null once the connection has ended. */
        String take() throws InterruptedException {
            String next = in.poll(5, TimeUnit.SECONDS);
            return next == null || next.equals("\u0000") ? null : next;
        }

        @Override
        public void onOpen(org.java_websocket.handshake.ServerHandshake handshake) {
        }

        @Override
        public void onMessage(String message) {
            in.add(message);
        }

        @Override
        public void onClose(int code, String reason, boolean remote) {
            in.add("\u0000");
        }

        @Override
        public void onError(Exception ex) {
        }
    }

    /** A browser that comes to an agent's port with a token that is not the server's, and is turned away. */
    private static void comeWithAnotherToken(Agent agent) throws Exception {
        FakeExtension stale = new FakeExtension(agent.bridge().getPort(), FakeExtension.ORIGIN, "f".repeat(64));
        stale.connectBlocking();
        await(() -> agent.bridge().lastCloseCode() == Protocol.CLOSE_UNAUTHORIZED, "the browser to be turned away");
    }

    @Test
    void whenTheBrowserCameWithAnotherTokenTheWindowComesUpByItselfOnceForTheNextToolThatFindsNone(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path keys) throws Exception {
        int port = freePort();
        Hub hub = hub(port, false, keys);
        AtomicInteger shown = new AtomicInteger();
        java.util.concurrent.atomic.AtomicBoolean up = new java.util.concurrent.atomic.AtomicBoolean();
        hub.window(() -> {
            shown.incrementAndGet();
            up.set(true);
        }, up::get);
        Client agent = new Client(port, TOKEN, () -> { }, "ide", keys);
        assertTrue(agent.connect());
        await(() -> hub.agents().size() == 1, "the agent");

        // No browser has come. One that is paired is on its way as a rule: no window for that.
        assertEquals(new BrowserService.Unpaired(false, false, false), hub.unpaired(false));
        assertEquals(0, shown.get());
        assertFalse(hub.standing());

        // A browser came with another token: now the user has to paste the server's, and the window comes up.
        comeWithAnotherToken(hub.agents().get(0));
        assertEquals(new BrowserService.Unpaired(false, true, true), hub.unpaired(false));
        assertEquals(1, shown.get());
        assertFalse(hub.standing(), "a window that came up by itself does not make the server stay");
        // Asked again, it is not brought to the front again: once is enough until something is paired.
        assertEquals(new BrowserService.Unpaired(false, true, true), hub.unpaired(false));
        assertEquals(1, shown.get());

        // The browser is paired with the server.
        FakeExtension ext = FakeExtension.paired(port, TOKEN);
        await(() -> hub.agents().get(0).bridge().isExtensionConnected(), "the pairing");
        assertEquals(new BrowserService.Unpaired(true, false, true), hub.unpaired(false));
        assertEquals(1, shown.get());

        // The browser goes, as when Chrome is closed: nothing is wrong with its token, and no window comes.
        ext.closeBlocking();
        await(() -> !hub.agents().get(0).bridge().isExtensionConnected(), "the browser to be gone");
        assertEquals(new BrowserService.Unpaired(false, false, true), hub.unpaired(false));
        assertEquals(1, shown.get());
        // It comes with another token again, as after a rotation: the window comes up once more.
        comeWithAnotherToken(hub.agents().get(0));
        assertEquals(new BrowserService.Unpaired(false, true, true), hub.unpaired(false));
        assertEquals(2, shown.get());
    }

    @Test
    void noWindowComesUpByItselfForACommandThatWantsNoneNorWhileTheUserHasTheBrowserSwitchedOff(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path keys) throws Exception {
        int port = freePort();
        Hub hub = hub(port, false, keys);
        AtomicInteger shown = new AtomicInteger();
        hub.window(shown::incrementAndGet);
        Client agent = new Client(port, TOKEN, () -> { }, "ide", keys);
        assertTrue(agent.connect());
        await(() -> hub.agents().size() == 1, "the agent");
        comeWithAnotherToken(hub.agents().get(0));
        // Run with --no-panel: it is known that the browser holds another token, and no window comes.
        assertEquals(new BrowserService.Unpaired(false, true, false), hub.unpaired(true));
        assertEquals(0, shown.get());
        // Switched off in the window: pairing would change nothing.
        hub.setHeld(true);
        assertEquals(new BrowserService.Unpaired(false, true, false), hub.unpaired(false));
        assertEquals(0, shown.get());
        hub.setHeld(false);
        // A server that has no display says so by having no window: the token comes from the command then.
        assertEquals(new BrowserService.Unpaired(false, true, false), hub.unpaired(false));
        assertEquals(1, shown.get(), "the window was asked for; that none came is the display's doing");
    }

    @Test
    void askedForItsWindowTheServerShowsItAndStaysForTheUser() throws Exception {
        int port = freePort();
        Link asker = new Link(java.io.InputStream.nullInputStream(), java.io.OutputStream.nullOutputStream(),
                new PrintStream(new ByteArrayOutputStream()), () -> TOKEN, port, true, () -> { });
        assertFalse(asker.show(), "no server runs: there is no window to ask for");

        Hub hub = hub(port, false);
        AtomicInteger shown = new AtomicInteger();
        hub.window(shown::incrementAndGet);
        assertFalse(hub.standing());
        assertTrue(asker.show());
        assertEquals(1, shown.get());
        // The user asked for it by hand: the server is theirs to stop now, and does not end with its agents.
        assertTrue(hub.standing());
        assertTrue(hub.agents().isEmpty(), "asking for the window makes no agent");
        // A command run with --panel has it shown as well.
        PipedOutputStream toLink = new PipedOutputStream();
        Link wishing = new Link(new PipedInputStream(toLink), java.io.OutputStream.nullOutputStream(),
                new PrintStream(new ByteArrayOutputStream()), () -> TOKEN, port, true, () -> { });
        assertTrue(wishing.connect());
        await(() -> shown.get() == 2, "the window to be asked for by the command's option");
        toLink.close();
    }

    @Test
    void anAgentAsksForTheWindowForItsUserAndTheServerDoesNotStayForIt(@org.junit.jupiter.api.io.TempDir java.nio.file.Path keys)
            throws Exception {
        int port = freePort();
        Hub hub = hub(port, false, keys);
        AtomicInteger shown = new AtomicInteger();
        java.util.concurrent.atomic.AtomicBoolean up = new java.util.concurrent.atomic.AtomicBoolean();
        hub.window(() -> {
            shown.incrementAndGet();
            up.set(true);
        }, up::get);
        assertEquals(BrowserService.PANEL_SHOWN, command(port, "ide", keys, "browser_show_panel"));
        assertEquals(1, shown.get());
        // Asked again, it is brought up again: the user may have hidden it meanwhile.
        assertEquals(BrowserService.PANEL_SHOWN, command(port, "ide", keys, "browser_show_panel"));
        assertEquals(2, shown.get());
        // It was the agent that asked, not the user's own command: the server still ends with its agents.
        assertFalse(hub.standing());

        // Where the window could not be made, the agent is told so.
        up.set(false);
        hub.window(shown::incrementAndGet, up::get);
        String none = command(port, "ide", keys, "browser_show_panel");
        assertTrue(none.contains("NO_WINDOW") && none.contains(BrowserService.PANEL_UNAVAILABLE), none);
    }

    @Test
    void anAgentWithAKeyIsTheSameAgentAtEveryCommandAndOneWithoutAKeyIsNot(@org.junit.jupiter.api.io.TempDir java.nio.file.Path keys)
            throws Exception {
        int port = freePort();
        Hub hub = hub(port, true, keys);
        hub.commandIdle(200);
        Client first = new Client(port, TOKEN, () -> { }, "ide", keys);
        assertTrue(first.connect());
        await(() -> hub.agents().size() == 1, "the agent to be with the server");
        String id = hub.agents().get(0).bridge().clientId();
        assertTrue(id.matches("a-[0-9a-f]{12}"), id);
        assertEquals(AgentKeys.idOf(AgentKeys.read(keys, "ide")), id, "the id is the one its key has");
        assertFalse(id.contains(AgentKeys.read(keys, "ide").substring(0, 8)), "and says nothing of the key");
        first.leave();
        await(() -> hub.agents().isEmpty(), "the agent to have been let go");

        // A command of it after that: the same key, so the same agent.
        Client again = new Client(port, TOKEN, () -> { }, "ide", keys);
        assertTrue(again.connect());
        await(() -> hub.agents().size() == 1, "the agent to be back");
        assertEquals(id, hub.agents().get(0).bridge().clientId());

        // A command without a key: another agent, with an id for this command, that goes with it.
        Client nameless = new Client(port, TOKEN, () -> { });
        assertTrue(nameless.connect());
        await(() -> hub.agents().size() == 2, "the second agent");
        String other = hub.agents().stream().map(a -> a.bridge().clientId()).filter(x -> !x.equals(id)).findFirst().orElseThrow();
        assertTrue(other.matches("c-[0-9a-f]{8}"), other);
        nameless.leave();
        await(() -> hub.agents().size() == 1, "the agent without a key to be gone with its command");

        // And an agent with a key of its own is a second one.
        Client another = new Client(port, TOKEN, () -> { }, "cli", keys);
        assertTrue(another.connect());
        await(() -> hub.agents().size() == 2, "the other agent");
        assertEquals(2, hub.agents().stream().map(a -> a.bridge().clientId()).distinct().count());
        assertFalse(AgentKeys.read(keys, "ide").equals(AgentKeys.read(keys, "cli")));
        assertFalse(AgentKeys.read(keys, "ide").equals(TOKEN), "an agent's key is not the pairing token");
    }

    /** One message to the server as a link writes it, and the server's answer to it. */
    private static JsonNode attachBy(int port, java.util.function.BiConsumer<tools.jackson.databind.node.ObjectNode, String> fill) throws Exception {
        RawLink raw = new RawLink(port);
        try {
            assertTrue(raw.connectBlocking(3, TimeUnit.SECONDS));
            String nonce = JSON.readTree(raw.take()).path("nonce").asString();
            String mine = "0123456789abcdef0123456789abcdef";
            tools.jackson.databind.node.ObjectNode ask = JSON.createObjectNode();
            ask.put("type", "attach").put("nonce", mine).put("link", Link.VERSION);
            ask.put("proof", Pairing.linkProof(TOKEN, nonce, mine));
            fill.accept(ask, AgentKeys.class.getSimpleName() + ":" + nonce + ":" + mine);
            raw.send(JSON.writeValueAsString(ask));
            return JSON.readTree(raw.take());
        } finally {
            raw.close();
        }
    }

    @Test
    void aProcessThatKnowsThePairingTokenAndNotAnAgentsKeyIsNotThatAgent(@org.junit.jupiter.api.io.TempDir java.nio.file.Path keys)
            throws Exception {
        int port = freePort();
        Hub hub = hub(port, true, keys);
        String key = AgentKeys.loadOrCreate(keys, "ide");

        // The pairing token is proven, and the agent's key is not: no proof, a made-up one, and one made with the token.
        assertEquals("agent_proof", attachBy(port, (ask, x) -> ask.put("agent", "ide")).path("reason").asString());
        assertEquals("agent_proof", attachBy(port, (ask, x) -> ask.put("agent", "ide").put("agentProof", "0".repeat(64))).path("reason").asString());
        assertEquals("agent_proof", attachBy(port, (ask, x) -> ask.put("agent", "ide")
                .put("agentProof", Pairing.linkProof(TOKEN, x.split(":")[1], x.split(":")[2]))).path("reason").asString());
        // A label that has no key, and one that is no label: neither is made an agent, and no key is made for it here.
        assertEquals("agent_proof", attachBy(port, (ask, x) -> ask.put("agent", "nobody").put("agentProof", "0".repeat(64))).path("reason").asString());
        assertEquals("agent_proof", attachBy(port, (ask, x) -> ask.put("agent", "../pairing-token").put("agentProof", "0".repeat(64))).path("reason").asString());
        assertTrue(AgentKeys.read(keys, "nobody").isEmpty());
        assertTrue(hub.agents().isEmpty(), "none of them is served");

        // With the key's proof it is that agent.
        JsonNode attached = attachBy(port, (ask, x) -> ask.put("agent", "ide")
                .put("agentProof", AgentKeys.proof(key, x.split(":")[1], x.split(":")[2])));
        assertEquals("attached", attached.path("type").asString());
    }

    @Test
    void commandsOfOneKeyAtOnceAreOneAgentWithOneSetOfSessions(@org.junit.jupiter.api.io.TempDir java.nio.file.Path keys) throws Exception {
        int port = freePort();
        Hub hub = hub(port, true, keys);
        AgentKeys.loadOrCreate(keys, "ide");
        Client first = new Client(port, TOKEN, () -> { }, "ide", keys);
        Client second = new Client(port, TOKEN, () -> { }, "ide", keys);
        CompletableFuture<Boolean> one = CompletableFuture.supplyAsync(first::connect);
        CompletableFuture<Boolean> two = CompletableFuture.supplyAsync(second::connect);
        assertTrue(one.get(10, TimeUnit.SECONDS) && two.get(10, TimeUnit.SECONDS), first.log() + second.log());
        Thread.sleep(200);
        assertEquals(1, hub.agents().size(), "one agent, whose two commands run at once");
        assertEquals(AgentKeys.idOf(AgentKeys.read(keys, "ide")), hub.agents().get(0).bridge().clientId());
    }

    @Test
    void anAgentTheUserRevokedHasNoToolAndAllowedAgainItIsANewAgent(@org.junit.jupiter.api.io.TempDir java.nio.file.Path keys) throws Exception {
        int port = freePort();
        Hub hub = hub(port, true, keys);
        FakeExtension ext = FakeExtension.paired(port, TOKEN);
        assertTrue(command(port, "ide", keys, "browser_status").contains("identity \"ide\": the same agent at every command"));
        String id = hub.agents().get(0).bridge().clientId();
        int sentBefore = ext.commands.size();

        // Revoked: its next command is refused, whatever the tool, and nothing is sent to a browser.
        AgentKeys.revoke(keys, "ide");
        assertTrue(command(port, "ide", keys, "browser_status").startsWith("Error [AGENT_REVOKED]"));
        assertTrue(command(port, "ide", keys, "browser_snapshot").startsWith("Error [AGENT_REVOKED]"));
        assertEquals(sentBefore, ext.commands.size(), "nothing reached the browser");
        assertTrue(AgentKeys.read(keys, "ide").isEmpty(), "its key is gone, and no key is made for a label that is revoked");
        // The agent it was is still kept by the server for a while: no command of the label reaches it any more.
        hub.commandIdle(200);
        await(() -> hub.agents().isEmpty(), "the revoked agent to have been let go");

        // Another agent was not touched by it.
        assertTrue(command(port, "cli", keys, "browser_status").contains("identity \"cli\""));

        // Allowed again: a new key, so a new agent. Nothing of the old one comes back to it.
        assertTrue(AgentKeys.allow(keys, "ide"));
        Client anew = new Client(port, TOKEN, () -> { }, "ide", keys);
        assertTrue(anew.connect());
        await(() -> hub.agents().stream().anyMatch(a -> "ide (command line)".equals(a.bridge().clientName())), "the agent, allowed again");
        assertFalse(hub.agents().stream().anyMatch(a -> a.bridge().clientId().equals(id)));
        ext.closeBlocking();
    }
}
