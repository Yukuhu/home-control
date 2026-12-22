package dev.andre.homecontrol.adapters.mac.protocol;

import dev.andre.homecontrol.adapters.net.FakeWebSocketServer;
import dev.andre.homecontrol.adapters.net.PinnedTls;
import dev.andre.homecontrol.testsupport.Fixtures;
import dev.andre.homecontrol.testsupport.TestTls;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * An in-process Mac Media Center speaking protocol v1 on {@code wss://127.0.0.1:<port>/hc}, answering from the
 * protocol's fixture files. Connections are independent, as on the real Mac: pairing and control may overlap.
 */
public final class FakeMacServer implements AutoCloseable {

    /** How the user answers a pairing prompt. {@code TIME_OUT} is the Mac's own prompt timing out. */
    public enum Prompt { ACCEPT, DECLINE, TIME_OUT, IGNORE }

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final SecureRandom RANDOM = new SecureRandom();

    /** The key in {@code paired.json}: what pairing hands out and what a paired {@code hello} must carry. */
    public static final String CLIENT_KEY = JSON.readTree(fixture("paired.json")).path("clientKey").asString();
    public static final String NAME = "Mac Media Center";
    /** The features {@code welcome.json} lists. */
    public static final List<String> FEATURES = JSON.readTree(fixture("welcome.json")).path("features")
            .valueStream().map(JsonNode::asString).toList();

    private final FakeWebSocketServer server;
    private final String fingerprint;
    private final BlockingQueue<JsonNode> commands = new LinkedBlockingQueue<>();
    /** Home Control's rows and answers ({@code feed.*}, {@code *Result}, {@code jellyfin}) sent. */
    private final BlockingQueue<JsonNode> feedAndAnswers = new LinkedBlockingQueue<>();
    private final AtomicReference<List<String>> lastHelloFeatures = new AtomicReference<>(List.of());
    private final List<FakeWebSocketServer.Connection> welcomed = new CopyOnWriteArrayList<>();
    // Keeps a push behind a connection's welcome and first state.
    private final Object pushes = new Object();
    private final Object prompts = new Object();
    private final AtomicInteger hellos = new AtomicInteger();
    private final AtomicInteger inUseRejections = new AtomicInteger();
    private final AtomicReference<String> nextWelcome = new AtomicReference<>();
    private final AtomicReference<String> nextPairingAnswer = new AtomicReference<>();
    private volatile Prompt prompt = Prompt.ACCEPT;
    private volatile boolean keyKnown = true;
    private volatile boolean ignoringHellos;
    private volatile boolean ignoringPings;
    private volatile boolean likeTheMac;
    /** Keys handed out while pairing like the Mac; CLIENT_KEY stays paired while keyKnown. */
    private final Set<String> pairedKeys = ConcurrentHashMap.newKeySet();
    private final Map<FakeWebSocketServer.Connection, String> welcomedKeys = new ConcurrentHashMap<>();
    private boolean holdingPrompts; // guarded by prompts
    private FakeWebSocketServer.Connection heldPrompt; // guarded by prompts

    /** A Mac whose TLS identity is {@code CN=mac-media-center.invalid}. */
    public FakeMacServer() throws IOException {
        this("mac-media-center.invalid");
    }

    /** A Mac with its own TLS identity: another common name is another certificate, so another fingerprint. */
    public FakeMacServer(String commonName) throws IOException {
        this(commonName, "127.0.0.1");
    }

    /** A Mac at {@code address}, a loopback address such as 127.0.0.2: another address is another device. */
    public FakeMacServer(String commonName, String address) throws IOException {
        fingerprint = PinnedTls.fingerprintOf(TestTls.certificate(commonName));
        server = FakeWebSocketServer.tls(new FakeWebSocketServer.Handler() {
            @Override
            public void onOpen(FakeWebSocketServer.Connection connection) {
                if (!MacConnection.PATH.equals(connection.path())) {
                    connection.close(); // The Mac serves only /hc.
                }
            }

            @Override
            public void onText(FakeWebSocketServer.Connection connection, String text) {
                received(connection, text);
            }
        }, commonName, address);
    }

    public int port() {
        return server.port();
    }

    /** The pin for this Mac's certificate. */
    public String fingerprint() {
        return fingerprint;
    }

    /** Completed WebSocket handshakes; a refused certificate never gets that far. */
    public int connections() {
        return server.connections();
    }

    /** Connections open now; one Home Control closed is gone once the Mac has answered its close. */
    public int openConnections() {
        return server.openConnections();
    }

    /** Every {@code hello} received, ignored ones included. A pairing one is counted once its prompt is open. */
    public int hellos() {
        return hellos.get();
    }

    /** The paired {@code hello}s refused with {@code rejected-in-use.json} while pairing {@link #pairLikeTheMac}. */
    public int inUseRejections() {
        return inUseRejections.get();
    }

    public void setPrompt(Prompt answer) {
        prompt = answer;
    }

    /**
     * While held, a prompt stays open and unanswered, and another pairing gets {@code rejected-busy.json}. Letting go
     * answers the held prompt as {@link #setPrompt} says. Only a held prompt makes the Mac busy: unlike the real Mac,
     * this fake does not withdraw a prompt when its connection closes.
     */
    public void holdPromptOpen(boolean hold) {
        FakeWebSocketServer.Connection held;
        synchronized (prompts) {
            holdingPrompts = hold;
            held = hold ? null : heldPrompt;
            if (!hold) {
                heldPrompt = null;
            }
        }
        if (held != null) {
            answerPrompt(held);
        }
    }

    /** The Mac forgets every client key: the next paired {@code hello} gets {@code rejected-unpaired.json}. */
    public void forgetPairings() {
        keyKnown = false;
        pairedKeys.clear();
    }

    public void ignoreHellos(boolean ignore) {
        ignoringHellos = ignore;
    }

    public void ignorePings(boolean ignore) {
        ignoringPings = ignore;
    }

    /**
     * Pairs and welcomes as the real Mac does ({@code ControlHub}): each accepted pairing hands out a new key, which
     * joins the keys already paired. While a welcomed connection is open, a paired {@code hello} with another key gets
     * {@code rejected-in-use.json}, and one with the same key replaces that connection, which is closed. A connection
     * Home Control closed counts as closed once its close has arrived here.
     */
    public void pairLikeTheMac(boolean like) {
        likeTheMac = like;
    }

    /** Sends the fixture {@code mac/v1/<fixtureName>} on every welcomed connection. */
    public void pushState(String fixtureName) {
        pushRaw(fixture(fixtureName));
    }

    /** Sends {@code text} as it is on every welcomed connection (closed ones fail silently). */
    public void pushRaw(String text) {
        synchronized (pushes) {
            welcomed.forEach(connection -> connection.send(text));
        }
    }

    /** Answers the next known-key {@code hello} with this text instead of {@code welcome.json}. */
    public void welcomeWith(String rawWelcome) {
        nextWelcome.set(rawWelcome);
    }

    /** Answers the next pairing prompt with this text instead of the answer {@link #setPrompt} chose. */
    public void pairWith(String rawAnswer) {
        nextPairingAnswer.set(rawAnswer);
    }

    /** The next {@code key} or {@code openLink} a welcomed connection sent; null after 5 s. */
    public JsonNode nextCommand() throws InterruptedException {
        return commands.poll(5, TimeUnit.SECONDS);
    }

    /**
     * The next {@code feed.snapshot}, {@code feed.rail}, {@code playResult}, {@code previewResult},
     * {@code refreshResult}, {@code jellyfin} or {@code jellyfinQuickConnectResult} a welcomed connection sent; null
     * after 5 s.
     */
    public JsonNode nextFeedOrAnswer() throws InterruptedException {
        return feedAndAnswers.poll(5, TimeUnit.SECONDS);
    }

    /** Drops the rows and answers received so far, so that the next ones are sent after this. */
    public void forgetFeedAndAnswers() {
        feedAndAnswers.clear();
    }

    /** The next one of {@code type}, skipping others; null after 5 s. */
    public JsonNode nextFeedOrAnswer(String type) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (true) {
            JsonNode message = feedAndAnswers.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            if (message == null || type.equals(message.path("type").asString(""))) {
                return message;
            }
        }
    }

    /** The features the last {@code hello} listed. */
    public List<String> lastHelloFeatures() {
        return lastHelloFeatures.get();
    }

    /** The Mac drops every connection without a close handshake; an open prompt is withdrawn. */
    public void dropConnections() {
        forgetConnections();
        server.dropAll();
    }

    /** A Mac that is switched off: open connections drop, new ones are closed before the handshake. */
    public void refuseConnections(boolean refuse) {
        if (refuse) {
            forgetConnections();
        }
        server.refuseConnections(refuse);
    }

    /** Before the drop: a client that reconnects at once must not be forgotten after it was welcomed again. */
    private void forgetConnections() {
        synchronized (pushes) {
            welcomed.clear();
            welcomedKeys.clear();
        }
        synchronized (prompts) {
            heldPrompt = null;
        }
    }

    private void received(FakeWebSocketServer.Connection connection, String text) {
        JsonNode message;
        try {
            message = JSON.readTree(text);
        } catch (JacksonException _) {
            return; // The Mac ignores what it cannot read.
        }
        switch (message.path("type").asString("")) {
            case "hello" -> hello(connection, message);
            case "ping" -> {
                if (!ignoringPings) {
                    connection.send(pong(message.get("id")));
                }
            }
            case "key", "openLink" -> {
                if (welcomed.contains(connection)) { // Before welcome the Mac ignores commands.
                    commands.add(message);
                }
            }
            case "feed.snapshot", "feed.rail", "playResult", "previewResult", "refreshResult",
                    "jellyfin", "jellyfinQuickConnectResult" -> {
                if (welcomed.contains(connection)) {
                    feedAndAnswers.add(message);
                }
            }
            default -> {
                // Unknown types are ignored, as the protocol says.
            }
        }
    }

    private void hello(FakeWebSocketServer.Connection connection, JsonNode hello) {
        lastHelloFeatures.set(hello.path("features").valueStream().map(JsonNode::asString).toList());
        if (ignoringHellos) {
            hellos.incrementAndGet();
            return;
        }
        if (!hello.has("clientKey")) {
            prompt(connection);
            return;
        }
        hellos.incrementAndGet();
        JsonNode key = hello.get("clientKey");
        String given = key.isString() ? key.asString() : null;
        if (given != null && (keyKnown && CLIENT_KEY.equals(given) || pairedKeys.contains(given))) {
            if (likeTheMac) {
                FakeWebSocketServer.Connection control = openWelcomedOtherThan(connection);
                if (control != null && !given.equals(welcomedKeys.get(control))) {
                    inUseRejections.incrementAndGet();
                    reject(connection, "rejected-in-use.json");
                    return;
                }
                if (control != null) {
                    control.closeNormally(); // Replaced: the same key is the same Home Control, restarted.
                }
                welcomedKeys.put(connection, given);
            }
            welcome(connection);
        } else {
            reject(connection, "rejected-unpaired.json");
        }
    }

    private FakeWebSocketServer.Connection openWelcomedOtherThan(FakeWebSocketServer.Connection connection) {
        synchronized (pushes) {
            return welcomed.stream().filter(other -> other != connection && other.isOpen()).findFirst().orElse(null);
        }
    }

    private void welcome(FakeWebSocketServer.Connection connection) {
        String welcome = nextWelcome.getAndSet(null);
        synchronized (pushes) {
            welcomed.add(connection);
            connection.send(welcome == null ? fixture("welcome.json") : welcome);
            connection.send(fixture("state-minimal.json"));
        }
    }

    private void prompt(FakeWebSocketServer.Connection connection) {
        boolean held;
        synchronized (prompts) {
            if (heldPrompt != null) {
                hellos.incrementAndGet();
                reject(connection, "rejected-busy.json");
                return;
            }
            connection.send(fixture("pair-prompt.json"));
            held = holdingPrompts;
            if (held) {
                heldPrompt = connection;
            }
            hellos.incrementAndGet(); // Counted once the prompt is open: a test may wait for it.
        }
        if (!held) {
            answerPrompt(connection);
        }
    }

    private void answerPrompt(FakeWebSocketServer.Connection connection) {
        String raw = nextPairingAnswer.getAndSet(null);
        if (raw != null) {
            connection.send(raw);
            return;
        }
        switch (prompt) {
            case ACCEPT -> {
                if (likeTheMac) {
                    byte[] bytes = new byte[32];
                    RANDOM.nextBytes(bytes);
                    String fresh = HexFormat.of().formatHex(bytes);
                    pairedKeys.add(fresh);
                    connection.send(paired(fresh));
                } else {
                    keyKnown = true;
                    connection.send(fixture("paired.json"));
                }
            }
            case DECLINE -> reject(connection, "rejected-declined.json");
            case TIME_OUT -> reject(connection, "rejected-timed-out.json");
            case IGNORE -> {
                // Nobody answers the prompt.
            }
        }
    }

    /** As the real Mac: the rejection, then a normal close. */
    private static void reject(FakeWebSocketServer.Connection connection, String fixtureName) {
        connection.send(fixture(fixtureName));
        connection.closeNormally();
    }

    private static String paired(String clientKey) {
        ObjectNode paired = (ObjectNode) JSON.readTree(fixture("paired.json"));
        paired.put("clientKey", clientKey);
        return JSON.writeValueAsString(paired);
    }

    private static String pong(JsonNode id) {
        ObjectNode pong = (ObjectNode) JSON.readTree(fixture("pong.json"));
        pong.set("id", id);
        return JSON.writeValueAsString(pong);
    }

    private static String fixture(String name) {
        try {
            return Fixtures.read("mac/v1/" + name);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void close() {
        server.close();
    }
}
