package dev.andre.homecontrol.adapters.net;

import dev.andre.homecontrol.testsupport.TestTls;

import javax.net.ServerSocketFactory;
import javax.net.ssl.SSLContext;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A minimal RFC 6455 server for TV fakes: text frames, fragmentation, ping, close; optional TLS with
 * a self-signed certificate for a host name that is not 127.0.0.1 — exactly what a TV presents.
 */
public final class FakeWebSocketServer implements AutoCloseable {

    @FunctionalInterface
    public interface Handler {
        default void onOpen(Connection connection) {
        }

        void onText(Connection connection, String text);
    }

    public static final class Connection {
        private final Socket socket;
        private final OutputStream out;
        private final String path;
        private final String query;

        Connection(Socket socket, OutputStream out, String path, String query) {
            this.socket = socket;
            this.out = out;
            this.path = path;
            this.query = query;
        }

        public String path() {
            return path;
        }

        /** The raw query string, or null. */
        public String query() {
            return query;
        }

        public void send(String text) {
            sendFrame(0x1, text.getBytes(StandardCharsets.UTF_8));
        }

        synchronized void sendFrame(int opcode, byte[] payload) {
            try {
                out.write(0x80 | opcode);
                if (payload.length < 126) {
                    out.write(payload.length);
                } else if (payload.length < 65_536) {
                    out.write(126);
                    out.write(payload.length >>> 8);
                    out.write(payload.length & 0xFF);
                } else {
                    out.write(127);
                    for (int shift = 56; shift >= 0; shift -= 8) {
                        out.write((int) (((long) payload.length >>> shift) & 0xFF));
                    }
                }
                out.write(payload);
                out.flush();
            } catch (IOException _) {
                close();
            }
        }

        /**
         * Starts a server-initiated close handshake (status 1000) as a real server does; the socket
         * closes once the client answers. Unlike {@link #close()}, nothing already sent can be lost.
         */
        public void closeNormally() {
            sendFrame(0x8, new byte[]{0x03, (byte) 0xE8});
        }

        /** False once either side closed it: a client's close is seen once its close frame or end of stream is read. */
        public boolean isOpen() {
            return !socket.isClosed();
        }

        public void close() {
            try {
                socket.close();
            } catch (IOException _) {
                // Already gone.
            }
        }

        /** Closes the socket with a reset (RST) instead of an orderly FIN. */
        public void reset() {
            try {
                socket.setSoLinger(true, 0);
            } catch (IOException _) {
                // Already gone; closing anyway.
            }
            close();
        }
    }

    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    private final ServerSocket server;
    private final Handler handler;
    private final boolean tls;
    /** Where requests that ask for no WebSocket go, or 0 to refuse them. */
    private final int httpPort;
    private final List<Connection> open = new CopyOnWriteArrayList<>();
    private final AtomicInteger handshakes = new AtomicInteger();
    private volatile boolean refusing;

    public static FakeWebSocketServer plain(Handler handler) throws IOException {
        return new FakeWebSocketServer(ServerSocketFactory.getDefault(), handler, false,
                InetAddress.getLoopbackAddress(), 0);
    }

    /**
     * As {@link #plain(Handler)}, for a device whose WebSocket shares a port with its HTTP API: every other request is
     * answered by the HTTP server on {@code httpPort}.
     */
    public static FakeWebSocketServer plainInFrontOf(int httpPort, Handler handler) throws IOException {
        return new FakeWebSocketServer(ServerSocketFactory.getDefault(), handler, false,
                InetAddress.getLoopbackAddress(), httpPort);
    }

    public static FakeWebSocketServer tls(Handler handler) throws IOException {
        return tls(handler, "fake-tv.invalid");
    }

    /** As {@link #tls(Handler)}, presenting a self-signed certificate for {@code CN=<commonName>}. */
    public static FakeWebSocketServer tls(Handler handler, String commonName) throws IOException {
        return tls(handler, TestTls.serverContext(commonName));
    }

    /** As {@link #tls(Handler)}, presenting the certificate of that context. */
    public static FakeWebSocketServer tls(Handler handler, SSLContext context) throws IOException {
        return new FakeWebSocketServer(context.getServerSocketFactory(), handler, true,
                InetAddress.getLoopbackAddress(), 0);
    }

    /**
     * As {@link #tls(Handler, String)}, listening at {@code address} alone (a loopback address such as 127.0.0.2): two
     * fakes at the same address are one device to Home Control.
     */
    public static FakeWebSocketServer tls(Handler handler, String commonName, String address) throws IOException {
        return new FakeWebSocketServer(TestTls.serverContext(commonName).getServerSocketFactory(), handler, true,
                InetAddress.getByName(address), 0);
    }

    private FakeWebSocketServer(ServerSocketFactory factory, Handler handler, boolean tls, InetAddress address,
                                int httpPort) throws IOException {
        this.server = factory.createServerSocket(0, 50, address);
        this.handler = handler;
        this.tls = tls;
        this.httpPort = httpPort;
        Thread.ofVirtual().name("fake-websocket-accept").start(this::acceptLoop);
    }

    public int port() {
        return server.getLocalPort();
    }

    public String url(String path) {
        return (tls ? "wss" : "ws") + "://" + server.getInetAddress().getHostAddress() + ":" + port() + path;
    }

    /** Completed WebSocket handshakes so far. */
    public int connections() {
        return handshakes.get();
    }

    /** Connections that are open now: one the client closed is gone once its close handshake is done. */
    public int openConnections() {
        return open.size();
    }

    /** A TV that is switched off: open connections drop, new ones are closed before the handshake. */
    public void refuseConnections(boolean refuse) {
        refusing = refuse;
        if (refuse) {
            dropAll();
        }
    }

    public void dropAll() {
        open.forEach(Connection::close);
        open.clear();
    }

    /**
     * As {@link #dropAll()}, but with a reset (RST) instead of a FIN. The JDK WebSocket reports a reset even while its
     * listener still handles a frame; an end of stream that arrives then on a plain connection, it loses.
     */
    public void resetAll() {
        open.forEach(Connection::reset);
        open.clear();
    }

    /** A port on which nothing listens, for "the plain port is closed" tests. */
    public static int closedPort() throws IOException {
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return probe.getLocalPort();
        }
    }

    private void acceptLoop() {
        while (!server.isClosed()) {
            Socket socket;
            try {
                socket = server.accept();
            } catch (IOException _) {
                return;
            }
            if (refusing) {
                try {
                    socket.close();
                } catch (IOException _) {
                    // Refused anyway.
                }
                continue;
            }
            Thread.ofVirtual().name("fake-websocket").start(() -> serve(socket));
        }
    }

    private void serve(Socket socket) {
        Connection connection = null;
        try (socket) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            String requestLine = readLine(in);
            String key = null;
            List<String> headers = new ArrayList<>();
            for (String line = readLine(in); !line.isEmpty(); line = readLine(in)) {
                headers.add(line);
                int colon = line.indexOf(':');
                if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase("Sec-WebSocket-Key")) {
                    key = line.substring(colon + 1).trim();
                }
            }
            if (key == null && httpPort != 0) {
                forward(requestLine, headers, in, out);
                return;
            }
            if (key == null || requestLine.split(" ").length < 2) {
                out.write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                return;
            }
            String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                    .digest((key + GUID).getBytes(StandardCharsets.US_ASCII)));
            out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String target = requestLine.split(" ")[1];
            int question = target.indexOf('?');
            connection = new Connection(socket, out,
                    question < 0 ? target : target.substring(0, question),
                    question < 0 ? null : target.substring(question + 1));
            open.add(connection);
            handshakes.incrementAndGet();
            handler.onOpen(connection);
            ByteArrayOutputStream message = new ByteArrayOutputStream();
            while (true) {
                int first = in.read();
                int second = in.read();
                if (first < 0 || second < 0) {
                    return;
                }
                int opcode = first & 0x0F;
                long length = second & 0x7F;
                if (length == 126) {
                    length = ((long) in.read() << 8) | in.read();
                } else if (length == 127) {
                    length = 0;
                    for (int i = 0; i < 8; i++) {
                        length = (length << 8) | in.read();
                    }
                }
                byte[] mask = (second & 0x80) == 0 ? null : in.readNBytes(4);
                byte[] payload = in.readNBytes((int) length);
                if (mask != null) {
                    for (int i = 0; i < payload.length; i++) {
                        payload[i] ^= mask[i % 4];
                    }
                }
                switch (opcode) {
                    case 0x0, 0x1 -> {
                        message.write(payload);
                        if ((first & 0x80) != 0) {
                            String text = message.toString(StandardCharsets.UTF_8);
                            message.reset();
                            handler.onText(connection, text);
                        }
                    }
                    case 0x8 -> {
                        connection.sendFrame(0x8, payload);
                        return;
                    }
                    case 0x9 -> connection.sendFrame(0xA, payload);
                    default -> {
                        // Binary and pong frames are not used by the TV protocols.
                    }
                }
            }
        } catch (IOException | GeneralSecurityException _) {
            // The client went away.
        } finally {
            if (connection != null) {
                open.remove(connection);
            }
        }
    }

    /** One request and its answer, passed on as they are but for {@code Connection}: this side serves one per socket. */
    private void forward(String requestLine, List<String> headers, InputStream in, OutputStream out) throws IOException {
        try (Socket api = new Socket(server.getInetAddress(), httpPort)) {
            StringBuilder head = new StringBuilder(requestLine).append("\r\n");
            int length = 0;
            for (String header : headers) {
                String name = header.substring(0, Math.max(0, header.indexOf(':'))).trim();
                if (name.equalsIgnoreCase("Content-Length")) {
                    length = Integer.parseInt(header.substring(header.indexOf(':') + 1).trim());
                }
                if (!name.equalsIgnoreCase("Connection")) {
                    head.append(header).append("\r\n");
                }
            }
            head.append("Connection: close\r\n\r\n");
            OutputStream request = api.getOutputStream();
            request.write(head.toString().getBytes(StandardCharsets.US_ASCII));
            request.write(in.readNBytes(length));
            request.flush();
            InputStream answer = new BufferedInputStream(api.getInputStream());
            String status = readLine(answer);
            if (!status.isEmpty()) {
                out.write((status + "\r\nConnection: close\r\n").getBytes(StandardCharsets.US_ASCII));
                answer.transferTo(out);
                out.flush();
            }
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        for (int c = in.read(); c >= 0 && c != '\n'; c = in.read()) {
            if (c != '\r') {
                line.write(c);
            }
        }
        return line.toString(StandardCharsets.US_ASCII);
    }

    @Override
    public void close() {
        dropAll();
        try {
            server.close();
        } catch (IOException _) {
            // Closing anyway.
        }
    }
}
