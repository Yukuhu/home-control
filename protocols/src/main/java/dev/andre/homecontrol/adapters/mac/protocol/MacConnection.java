package dev.andre.homecontrol.adapters.mac.protocol;

import dev.andre.homecontrol.adapters.net.DeviceTimeoutException;
import dev.andre.homecontrol.adapters.net.DeviceUris;
import dev.andre.homecontrol.adapters.net.PinnedTls;
import dev.andre.homecontrol.adapters.net.TextWebSocket;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * One protocol v1 connection to a Mac Media Center at {@code wss://host:port/hc}. Blocking API with one request at a
 * time: {@code hello} or {@code pair} once, then {@code ping} from one caller; {@code key} and {@code openLink} only
 * send. Never call it from a {@link Listener} callback. Frames are never logged: they carry the client key and links.
 */
public final class MacConnection implements AutoCloseable {

    public static final String PATH = "/hc";

    /**
     * Called on the HTTP client's threads (a close found by a failed send is reported on the sender's thread); never
     * send from inside it. A {@link #close()} from this side is not reported.
     */
    public interface Listener {
        void onState(MacState state);

        void onClosed(String reason);

        /**
         * A request from the Mac ({@code requests.v1}). Called on the HTTP client's threads, as the rest: hand it to
         * a thread of your own before answering it.
         */
        default void onRequest(MacRequest request) {
        }

        /**
         * A code to approve ({@code jellyfin.v1}); called as {@link #onRequest} is, and the code is never to be
         * logged.
         */
        default void onQuickConnect(MacQuickConnect request) {
        }

        /** The Mac's Jellyfin app ({@code jellyfin.v1}); called as {@link #onRequest} is. */
        default void onJellyfinClient(MacJellyfinClient client) {
        }
    }

    /** What a waiting request reads: an answer from the Mac, or the end of the connection behind its last answer. */
    private sealed interface Answer {
        record Received(MacInbound message) implements Answer {
        }

        record Closed(String reason) implements Answer {
        }
    }

    private static final Logger log = LoggerFactory.getLogger(MacConnection.class);

    /**
     * Answers kept for the request in flight; more are dropped. A request reads one or two, and a ping drops the
     * rest as it reads them, so only a Mac flooding Home Control reaches this.
     */
    static final int MAX_ANSWERS = 8;
    /** The longest refusal text taken from the Mac into a log or a message. */
    static final int MAX_REFUSAL_CHARS = 200;
    private static final Pattern NOT_ONE_LINE = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]");

    private final MacOptions options;
    private final Listener listener;
    // One place more than MAX_ANSWERS: the end of the connection always finds room behind them.
    private final BlockingQueue<Answer> answers = new LinkedBlockingQueue<>(MAX_ANSWERS + 1);
    private final AtomicLong pingIds = new AtomicLong();
    // Assigned only inside open(), before the connection is returned; TextWebSocket synchronizes itself.
    @SuppressWarnings("java:S3077")
    private volatile TextWebSocket socket;
    private final AtomicReference<String> closedReason = new AtomicReference<>();
    /** Whether a request waits for an answer: an answer nobody asked for is dropped, not kept until the next ping. */
    volatile boolean expecting;

    // Package-private, as are expecting, received, closedByTheMac and next: MacConnectionTest feeds a connection
    // frames without a socket, to show what a waiting request reads whatever the threads' timing.
    MacConnection(MacOptions options, Listener listener) {
        this.options = options;
        this.listener = listener;
    }

    /** A certificate other than the pinned one is {@link MacPairingException.Reason#CERTIFICATE_CHANGED}. */
    public static MacConnection open(HttpClient http, String host, MacOptions options, Listener listener)
            throws IOException {
        MacConnection connection = new MacConnection(options, listener);
        TextWebSocket.Listener frames = new TextWebSocket.Listener() {
            @Override
            public void onText(String text) {
                connection.received(text);
            }

            @Override
            public void onClosed(String reason) {
                connection.closedByTheMac(reason);
            }
        };
        try {
            connection.socket = TextWebSocket.connect(http, DeviceUris.of("wss", host, options.port(), PATH),
                    options.connectTimeout(), frames);
        } catch (IOException e) {
            // No socket is open yet; a connection that is not handed to the caller is closed all the same.
            connection.close();
            if (PinnedTls.isCertificateMismatch(e)) {
                MacPairingException changed = new MacPairingException(MacPairingException.Reason.CERTIFICATE_CHANGED,
                        "The Mac at " + host + " presents a different certificate from the one recorded at pairing",
                        false);
                changed.initCause(e);
                throw changed;
            }
            throw e;
        }
        return connection;
    }

    /** Connects as a paired client: {@code hello.clientKey()} is required. */
    public Welcome hello(Hello hello) throws IOException {
        if (hello.clientKey() == null || hello.clientKey().isBlank()) {
            throw new IllegalArgumentException("A paired hello carries the client key");
        }
        MacInbound answer;
        expecting = true;
        try {
            send(MacMessages.hello(hello));
            answer = next(options.requestTimeout(), MacInbound.Pong.class::isInstance);
        } finally {
            expecting = false;
        }
        return switch (answer) {
            case null -> throw new DeviceTimeoutException(
                    "The Mac did not answer hello " + within(options.requestTimeout()));
            case MacInbound.WelcomeMessage(Welcome welcome) when welcome.features().contains(Hello.FEATURE_CONTROL) ->
                    welcome;
            case MacInbound.WelcomeMessage _ ->
                    throw new MacProtocolException("The Mac does not offer " + Hello.FEATURE_CONTROL);
            case MacInbound.Rejected rejected when "unpaired".equals(rejected.reasonCode()) ->
                    throw new MacPairingException(MacPairingException.Reason.UNPAIRED,
                            "The Mac no longer knows this Home Control");
            case MacInbound.Rejected rejected -> throw new MacProtocolException(refusal(rejected));
            default -> throw unexpected(answer, "hello");
        };
    }

    /**
     * Asks the Mac to pair: {@code hello.clientKey()} must be null. Waits the request timeout for the prompt to open,
     * then {@code promptTimeout} for the user to answer it.
     */
    public Paired pair(Hello hello, Duration promptTimeout) throws IOException {
        if (hello.clientKey() != null) {
            throw new IllegalArgumentException("A pairing hello carries no client key");
        }
        MacInbound answer;
        expecting = true;
        try {
            send(MacMessages.hello(hello));
            answer = next(options.requestTimeout(), MacInbound.Pong.class::isInstance);
            switch (answer) {
                case null -> throw new DeviceTimeoutException(
                        "The Mac did not answer the pairing request " + within(options.requestTimeout()));
                case MacInbound.PairPrompt _ -> answer = next(promptTimeout, MacInbound.Pong.class::isInstance);
                case MacInbound.Rejected rejected -> throw pairingRefused(rejected);
                default -> throw unexpected(answer, "the pairing request");
            }
        } finally {
            expecting = false;
        }
        return switch (answer) {
            case null -> throw new MacPairingException(MacPairingException.Reason.TIMED_OUT,
                    "Nobody answered the pairing request on the Mac " + within(promptTimeout), false);
            case MacInbound.PairedMessage(Paired paired)
                    when paired.clientKey() != null && !paired.clientKey().isBlank() -> paired;
            case MacInbound.PairedMessage _ -> throw new MacProtocolException("The Mac sent no client key");
            case MacInbound.Rejected rejected -> throw pairingRefused(rejected);
            default -> throw unexpected(answer, "the pairing prompt");
        };
    }

    public void key(String key, String press) throws IOException {
        send(MacMessages.key(key, press));
    }

    /** The link is never repeated in an exception or a log: its query may carry credentials. */
    public void openLink(String uri) throws IOException {
        send(MacMessages.openLink(uri));
    }

    /** Sends Home Control's rows ({@code feed.snapshot}); only sends. */
    public void feedSnapshot(long version, List<MacFeedRail> rails) throws IOException {
        send(MacMessages.feedSnapshot(version, rails));
    }

    /** Sends one changed row of the snapshot of {@code version} ({@code feed.rail}); only sends. */
    public void feedRail(long version, MacFeedRail rail) throws IOException {
        send(MacMessages.feedRail(version, rail));
    }

    /** Answers one of the Mac's requests; only sends. */
    public void answer(MacAnswer answer) throws IOException {
        send(MacMessages.answer(answer));
    }

    /** Tells the Mac which Jellyfin server and user to use ({@code jellyfin}); only sends. */
    public void jellyfin(String serverUrl, String serverId, String userId) throws IOException {
        send(MacMessages.jellyfin(serverUrl, serverId, userId));
    }

    /** Answers one of the Mac's Quick Connect codes ({@code jellyfinQuickConnectResult}); only sends. */
    public void quickConnectResult(MacQuickConnectResult result) throws IOException {
        send(MacMessages.quickConnectResult(result));
    }

    /** Fails with {@link DeviceTimeoutException} when the matching {@code pong} does not come in time. */
    public void ping() throws IOException {
        long id = pingIds.incrementAndGet();
        // Anything but this ping's pong is skipped, a late pong to an earlier ping that timed out included.
        Predicate<MacInbound> notThisPong =
                answer -> !(answer instanceof MacInbound.Pong(long answered) && answered == id);
        MacInbound pong;
        expecting = true;
        try {
            send(MacMessages.ping(id));
            pong = next(options.requestTimeout(), notThisPong);
        } finally {
            expecting = false;
        }
        if (pong == null) {
            throw new DeviceTimeoutException("The Mac did not answer a ping " + within(options.requestTimeout()));
        }
    }

    private void send(String text) throws IOException {
        String closed = closedReason.get();
        if (closed != null) {
            throw new IOException(closed);
        }
        socket.send(text);
    }

    /**
     * The next answer that {@code skip} does not match, or null when none comes within {@code timeout}. Reaching the
     * end of the connection fails the request; an answer the Mac sent before closing still comes first.
     */
    MacInbound next(Duration timeout, Predicate<MacInbound> skip) throws IOException {
        long deadline = System.nanoTime() + timeout.toNanos();
        try {
            while (true) {
                Answer answer = answers.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
                switch (answer) {
                    case null -> {
                        return null;
                    }
                    case Answer.Closed(String reason) -> throw new IOException(reason);
                    case Answer.Received(MacInbound message) when skip.test(message) -> log.debug(
                            "Skipping a {} from the Mac", message.getClass().getSimpleName());
                    case Answer.Received(MacInbound message) -> {
                        return message;
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for the Mac", e);
        }
    }

    void received(String text) {
        switch (MacMessages.parse(text)) {
            case MacInbound.StateMessage(MacState state) -> {
                try {
                    listener.onState(state);
                } catch (RuntimeException e) {
                    log.warn("Applying a Mac state update failed", e);
                }
            }
            case MacInbound.RequestMessage(MacRequest request) -> {
                try {
                    listener.onRequest(request);
                } catch (RuntimeException e) {
                    log.warn("Taking a request from the Mac failed", e);
                }
            }
            case MacInbound.QuickConnectMessage(MacQuickConnect request) -> {
                try {
                    listener.onQuickConnect(request);
                } catch (RuntimeException e) {
                    log.warn("Taking a Quick Connect code from the Mac failed", e);
                }
            }
            case MacInbound.JellyfinClientMessage(MacJellyfinClient client) -> {
                try {
                    listener.onJellyfinClient(client);
                } catch (RuntimeException e) {
                    log.warn("Taking the Mac's Jellyfin app failed", e);
                }
            }
            case MacInbound.Ignored(String why) -> log.debug("Ignoring a message from the Mac: {}", why);
            case MacInbound answer -> keep(answer);
        }
    }

    /**
     * Only frames call this, one at a time, and the end of the connection is queued once: so the end always finds
     * the place kept for it.
     */
    private void keep(MacInbound answer) {
        if (!expecting) {
            log.debug("Dropping a {} from the Mac that no request waits for", answer.getClass().getSimpleName());
        } else if (answers.size() >= MAX_ANSWERS) {
            log.debug("Dropping a {} from the Mac: {} answers are already waiting", answer.getClass().getSimpleName(),
                    MAX_ANSWERS);
        } else {
            answers.add(new Answer.Received(answer));
        }
    }

    void closedByTheMac(String reason) {
        failEverythingWaiting("The Mac closed the connection: " + reason);
        listener.onClosed(reason);
    }

    /**
     * Queued behind the answers already received: a {@code rejected} just before a close still reaches its waiter.
     * The first end counts; a later close finds the connection already ended.
     */
    private void failEverythingWaiting(String reason) {
        if (closedReason.compareAndSet(null, reason)) {
            answers.add(new Answer.Closed(reason));
        }
    }

    private static MacProtocolException pairingRefused(MacInbound.Rejected rejected) {
        return switch (rejected.reasonCode()) {
            case "declined" -> new MacPairingException(MacPairingException.Reason.DECLINED,
                    "Pairing was declined on the Mac");
            case "timedOut" -> new MacPairingException(MacPairingException.Reason.TIMED_OUT,
                    "Nobody answered the pairing request on the Mac");
            case "busy" -> new MacPairingException(MacPairingException.Reason.BUSY,
                    "The Mac is already showing a pairing request");
            case null, default -> new MacProtocolException(refusal(rejected));
        };
    }

    /**
     * The Mac's own words for an unknown refusal; they are meant for logs and hold no secret. They are the peer's, so
     * they come on one line and cut to {@link #MAX_REFUSAL_CHARS}.
     */
    static String refusal(MacInbound.Rejected rejected) {
        String reason = oneLine(rejected.reason());
        if (!reason.isEmpty()) {
            return reason;
        }
        String code = oneLine(rejected.reasonCode());
        return code.isEmpty() ? "The Mac refused without a reason" : "The Mac refused (" + code + ")";
    }

    /** Control, format and line-separator characters become spaces; a text longer than the limit is cut, with "…". */
    private static String oneLine(String text) {
        if (text == null) {
            return "";
        }
        String flat = NOT_ONE_LINE.matcher(text).replaceAll(" ").strip();
        if (flat.length() <= MAX_REFUSAL_CHARS) {
            return flat;
        }
        int end = MAX_REFUSAL_CHARS - 1;
        if (Character.isHighSurrogate(flat.charAt(end - 1))) {
            end--;
        }
        return flat.substring(0, end) + "…";
    }

    private static MacProtocolException unexpected(MacInbound answer, String request) {
        return new MacProtocolException("The Mac answered " + request + " with an unexpected "
                + answer.getClass().getSimpleName());
    }

    private static String within(Duration timeout) {
        long seconds = timeout.toSeconds();
        if (seconds == 0) {
            return "within " + timeout.toMillis() + " ms";
        }
        return "within " + seconds + (seconds == 1 ? " second" : " seconds");
    }

    /**
     * Fails a request still waiting at once, then closes the socket. Closing from this side is never reported to the
     * listener, so a request in flight would otherwise wait out its whole timeout and then fail as unanswered.
     */
    @Override
    public void close() {
        failEverythingWaiting("The connection to the Mac was closed");
        TextWebSocket open = socket;
        if (open != null) {
            open.close();
        }
    }
}
