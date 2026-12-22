package dev.andre.homecontrol.adapters.webos.protocol;

import dev.andre.homecontrol.adapters.net.DeviceText;
import dev.andre.homecontrol.adapters.net.DeviceTimeoutException;
import dev.andre.homecontrol.adapters.net.DeviceUris;
import dev.andre.homecontrol.adapters.net.TextWebSocket;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * One SSAP session with an LG TV: the JSON main socket (requests matched to answers by id,
 * subscriptions that keep their id) plus the line-based pointer input socket for buttons,
 * opened on first use. Blocking API; never call it from a subscription callback. Frames are
 * never logged: the registration answer carries the client key.
 */
public final class SsapConnection implements AutoCloseable {

    private static final String PAYLOAD_FIELD = "payload";
    private static final String ERROR_FIELD = "error";

    static final String REGISTER_ID = "register_0";

    private static final Logger log = LoggerFactory.getLogger(SsapConnection.class);

    private final HttpClient http;
    private final String host;
    private final SsapOptions options;
    private final Map<String, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
    private final Map<String, Consumer<JsonNode>> subscriptions = new ConcurrentHashMap<>();
    private final BlockingQueue<JsonNode> registration = new LinkedBlockingQueue<>();
    private final AtomicInteger ids = new AtomicInteger();
    // Assigned only inside open(), before the connection is returned; TextWebSocket synchronizes itself.
    @SuppressWarnings("java:S3077")
    private volatile TextWebSocket socket;
    private volatile String closedReason;
    private PointerAttempt pointer; // guarded by this
    /** Done once the newest button press was sent or failed; the next one waits for it. */
    private CompletableFuture<Void> lastPress = CompletableFuture.completedFuture(null); // guarded by this

    private SsapConnection(HttpClient http, String host, SsapOptions options) {
        this.http = http;
        this.host = host;
        this.options = options;
    }

    /**
     * wss://host:securePort, so the client key in the registration crosses the LAN encrypted; ws://host:port only for
     * a TV that refuses that connection, as older firmware without the TLS port does. A TLS port that does not answer,
     * or does not finish the handshake, fails the attempt: whoever keeps it from answering would get the key in clear.
     */
    public static SsapConnection open(HttpClient http, String host, SsapOptions options, Consumer<String> onClosed)
            throws IOException {
        SsapConnection connection = new SsapConnection(http, host, options);
        TextWebSocket.Listener listener = new TextWebSocket.Listener() {
            @Override
            public void onText(String text) {
                connection.dispatch(text);
            }

            @Override
            public void onClosed(String reason) {
                connection.failEverythingWaiting(reason);
                onClosed.accept(reason);
            }
        };
        try {
            connection.socket = TextWebSocket.connect(http, DeviceUris.of("wss", host, options.securePort(), ""),
                    options.connectTimeout(), listener);
        } catch (IOException secureFailed) {
            if (!refused(secureFailed)) {
                throw secureFailed;
            }
            try {
                connection.socket = TextWebSocket.connect(http, DeviceUris.of("ws", host, options.port(), ""),
                        options.connectTimeout(), listener);
            } catch (IOException plainFailed) {
                plainFailed.addSuppressed(secureFailed);
                throw plainFailed;
            }
        }
        return connection;
    }

    /**
     * Whether nothing took the connection. The JDK reports a timeout as an {@code HttpTimeoutException} and a handshake
     * that failed as an {@code SSLException}; it does not tell a refusal from a host there is no way to, but then the
     * plain port cannot be reached either.
     */
    private static boolean refused(IOException failed) {
        return failed.getCause() instanceof ConnectException;
    }

    /** {@link #register(String, Duration, Runnable)} for a caller that shows nothing while the TV asks. */
    public String register(String clientKey, Duration promptTimeout) throws IOException {
        return register(clientKey, promptTimeout, () -> { });
    }

    /**
     * With a stored key the TV answers {@code registered} at once. Without one, or with one it forgot, it answers
     * {@code response} with {@code pairingType: PROMPT}, shows the prompt, then sends {@code registered} (accepted) or
     * {@code error} (declined). {@code onPrompt} runs when the prompt is up, and the answer then has
     * {@code promptTimeout}. The key returned is the one to store: after a prompt it may be a new one. The TV's error
     * is {@link DeviceText#quote quoted}, as a request's is.
     */
    public String register(String clientKey, Duration promptTimeout, Runnable onPrompt) throws IOException {
        registration.clear();
        socket.send(SsapMessages.register(clientKey));
        JsonNode answer = awaitRegistration(options.requestTimeout());
        if (answer == null) {
            throw new IOException("The TV did not answer the registration within "
                    + options.requestTimeout().toSeconds() + " seconds");
        }
        boolean prompted = type(answer).equals("response")
                && answer.path(PAYLOAD_FIELD).path("pairingType").asString("").equals("PROMPT");
        if (prompted) {
            onPrompt.run();
            answer = awaitRegistration(promptTimeout);
            if (answer == null) {
                throw new SsapPairingException(SsapPairingException.Reason.TIMED_OUT,
                        "Nobody answered the prompt on the TV within " + promptTimeout.toSeconds() + " seconds");
            }
        }
        return switch (type(answer)) {
            case "registered" -> {
                String key = answer.path(PAYLOAD_FIELD).path("client-key").asString("");
                if (key.isEmpty()) {
                    throw new SsapException("The TV registered this client without a client key");
                }
                yield key;
            }
            case ERROR_FIELD -> throw new SsapPairingException(
                    clientKey == null || prompted ? SsapPairingException.Reason.DECLINED
                            : SsapPairingException.Reason.KEY_REJECTED,
                    DeviceText.quote(answer.path(ERROR_FIELD).asString("The TV refused the registration")));
            case "closed" -> throw new IOException("The TV closed the connection during registration");
            default -> throw new SsapException("Unexpected registration answer of type " + type(answer));
        };
    }

    public JsonNode request(String uri, ObjectNode payload) throws IOException {
        return payloadOf(uri, send("req_" + ids.incrementAndGet(), "request", uri, payload));
    }

    /** Sends without waiting; for {@code system/turnOff}, whose answer is unreliable while the TV shuts down. */
    public void fire(String uri, ObjectNode payload) throws IOException {
        socket.send(SsapMessages.command("req_" + ids.incrementAndGet(), "request", uri, payload));
    }

    /** {@code onPayload} receives the first answer's payload and every later push for this subscription. */
    public void subscribe(String uri, Consumer<JsonNode> onPayload) throws IOException {
        String id = "sub_" + ids.incrementAndGet();
        subscriptions.put(id, onPayload);
        try {
            payloadOf(uri, send(id, "subscribe", uri, SsapMessages.empty()));
        } catch (IOException e) {
            subscriptions.remove(id);
            throw e;
        }
    }

    /**
     * Presses a button of the remote. The first press opens the pointer input socket; those that come meanwhile share
     * that attempt and fail with its reason. Presses reach the TV in the order they came in. Each waits for its turn
     * no longer than a request waits for its answer, and one that gave up is never sent later.
     */
    public void button(String name) throws IOException {
        long deadline = System.nanoTime() + options.requestTimeout().toNanos();
        CompletableFuture<Void> pressed = new CompletableFuture<>();
        CompletableFuture<Void> before;
        PointerAttempt attempt;
        // Held for an instant only: whoever waits for the TV does so outside, so close() never waits behind a press.
        synchronized (this) {
            if (pointer == null || !pointer.usable()) {
                if (pointer != null) {
                    pointer.end(unanswered(SsapUris.POINTER_INPUT_SOCKET));
                }
                pointer = new PointerAttempt(deadline);
                pointer.opener.start();
            }
            attempt = pointer;
            before = lastPress;
            lastPress = pressed;
        }
        try {
            TextWebSocket opened = await(attempt.opened, SsapUris.POINTER_INPUT_SOCKET, deadline);
            await(before, SsapUris.POINTER_INPUT_SOCKET, deadline);
            opened.send(SsapMessages.button(name));
        } finally {
            pressed.complete(null);
        }
    }

    /**
     * One attempt to open the pointer input socket, and the socket it opened, on a thread of its own: a press that is
     * given up does not end it for the others. Once the press that started it gave up, the next one starts another.
     */
    private final class PointerAttempt {

        private final CompletableFuture<TextWebSocket> opened = new CompletableFuture<>();
        private final Thread opener = Thread.ofVirtual().name("webos-pointer").unstarted(this::open);
        private final long deadline;

        private PointerAttempt(long deadline) {
            this.deadline = deadline;
        }

        private void open() {
            try {
                TextWebSocket connected = connect();
                if (!opened.complete(connected)) {
                    connected.close(); // given up meanwhile
                }
            } catch (IOException | RuntimeException e) {
                opened.completeExceptionally(e);
            }
        }

        private TextWebSocket connect() throws IOException {
            String path = request(SsapUris.POINTER_INPUT_SOCKET, SsapMessages.empty()).path("socketPath").asString("");
            if (path.isEmpty()) {
                throw new SsapException("The TV did not offer a pointer input socket");
            }
            TextWebSocket.Listener listener = new TextWebSocket.Listener() {
                @Override
                public void onText(String text) {
                    // Pointer input is a write-only channel; incoming text has no protocol meaning.
                }

                @Override
                public void onClosed(String reason) {
                    log.debug("Pointer input socket closed: {}", reason);
                }
            };
            return TextWebSocket.connect(http, pointerSocket(path), options.connectTimeout(), listener);
        }

        /**
         * The pointer input socket on the TV itself. The TV's answer names it, but only its scheme, port and path are
         * used: whatever host it names, this server opens no socket to another machine.
         */
        private URI pointerSocket(String socketPath) throws IOException {
            URI offered;
            try {
                offered = new URI(socketPath);
            } catch (URISyntaxException _) {
                throw new SsapException("The TV offered an unusable pointer input socket");
            }
            String scheme = offered.getScheme() == null ? "" : offered.getScheme().toLowerCase(Locale.ROOT);
            if (!(scheme.equals("ws") || scheme.equals("wss")) || offered.getRawPath() == null) {
                throw new SsapException("The TV offered an unusable pointer input socket");
            }
            int defaultPort = scheme.equals("wss") ? options.securePort() : options.port();
            String query = offered.getRawQuery() == null ? "" : "?" + offered.getRawQuery();
            return DeviceUris.of(scheme, host, offered.getPort() > 0 ? offered.getPort() : defaultPort,
                    offered.getRawPath() + query);
        }

        /** Still being opened in time, or open. */
        private boolean usable() {
            return switch (opened.state()) {
                case RUNNING -> System.nanoTime() - deadline < 0;
                case SUCCESS -> opened.resultNow().isOpen();
                case FAILED, CANCELLED -> false;
            };
        }

        /** Closes the socket; an attempt that has none yet ends at once, and the presses waiting for it fail. */
        private void end(IOException reason) {
            if (opened.completeExceptionally(reason)) {
                opener.interrupt();
            } else if (opened.state() == Future.State.SUCCESS) {
                opened.resultNow().close();
            }
        }
    }

    /** The TV's error and errorText are {@link DeviceText#quote quoted}: it may echo the URL it was asked to open. */
    static JsonNode payloadOf(String uri, JsonNode message) throws SsapException {
        JsonNode payload = message.path(PAYLOAD_FIELD);
        if (type(message).equals(ERROR_FIELD)) {
            String error = DeviceText.quote(message.path(ERROR_FIELD).asString("unknown error"));
            String errorText = DeviceText.quote(payload.path("errorText").asString(""));
            throw new SsapException(uri + " failed: " + error + (errorText.isEmpty() ? "" : " (" + errorText + ")"));
        }
        JsonNode returnValue = payload.path("returnValue");
        if (!returnValue.isMissingNode() && !returnValue.asBoolean(true)) {
            throw new SsapException(uri + " failed: "
                    + DeviceText.quote(payload.path("errorText").asString("the TV refused")));
        }
        return payload;
    }

    private JsonNode send(String id, String type, String uri, ObjectNode payload) throws IOException {
        if (closedReason != null) {
            throw new IOException(closedReason);
        }
        CompletableFuture<JsonNode> answer = new CompletableFuture<>();
        pending.put(id, answer);
        try {
            socket.send(SsapMessages.command(id, type, uri, payload));
            return await(answer, uri, System.nanoTime() + options.requestTimeout().toNanos());
        } finally {
            pending.remove(id);
        }
    }

    /** What {@code answer} brings by {@code deadline}, one request timeout after the caller asked for {@code uri}. */
    private <T> T await(CompletableFuture<T> answer, String uri, long deadline) throws IOException {
        try {
            return answer.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException _) {
            throw unanswered(uri);
        } catch (ExecutionException e) {
            throw e.getCause() instanceof IOException io ? io : new IOException(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for " + uri, e);
        }
    }

    private DeviceTimeoutException unanswered(String uri) {
        return new DeviceTimeoutException("No answer from the TV to " + uri + " within "
                + options.requestTimeout().toSeconds() + " seconds");
    }

    private JsonNode awaitRegistration(Duration timeout) throws IOException {
        try {
            return registration.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while registering", e);
        }
    }

    private void dispatch(String text) {
        JsonNode message;
        try {
            message = SsapMessages.JSON.readTree(text);
        } catch (JacksonException _) {
            log.debug("Ignoring a message from the TV that is not JSON");
            return;
        }
        String id = message.path("id").asString("");
        if (id.equals(REGISTER_ID)) {
            registration.add(message);
            return;
        }
        CompletableFuture<JsonNode> waiting = pending.remove(id);
        if (waiting != null) {
            waiting.complete(message);
        }
        Consumer<JsonNode> subscriber = subscriptions.get(id);
        if (subscriber != null && type(message).equals("response")) {
            try {
                subscriber.accept(message.path(PAYLOAD_FIELD));
            } catch (RuntimeException e) {
                log.warn("Applying a webOS state update failed", e);
            }
        }
    }

    private void failEverythingWaiting(String reason) {
        failEverythingWaiting(new IOException("The TV closed the connection: " + reason));
    }

    private void failEverythingWaiting(IOException closed) {
        closedReason = closed.getMessage();
        pending.values().forEach(future -> future.completeExceptionally(closed));
        registration.add(SsapMessages.JSON.createObjectNode().put("type", "closed"));
    }

    private static String type(JsonNode message) {
        return message.path("type").asString("");
    }

    /**
     * Fails every request and button press still waiting, then closes both sockets. Closing from this side is never
     * reported to the listener, so a command in flight would otherwise wait out its whole timeout and then fail as
     * unanswered. Nothing here waits for the TV, also not while it hangs on the pointer socket.
     */
    @Override
    public void close() {
        IOException reason = new IOException("The connection to the TV was closed");
        failEverythingWaiting(reason);
        TextWebSocket main = socket;
        if (main != null) {
            main.close();
        }
        PointerAttempt attempt;
        synchronized (this) {
            attempt = pointer;
        }
        if (attempt != null) {
            attempt.end(reason);
        }
    }
}
