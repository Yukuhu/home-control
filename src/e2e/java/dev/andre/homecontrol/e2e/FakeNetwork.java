package dev.andre.homecontrol.e2e;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The network between a browser and the application: relays every connection to it, counts the event streams the
 * browser holds open, and can lose them the way a Wi-Fi does for a phone that sleeps: from then on nothing passes, and
 * neither end is told. Connections opened later pass as before.
 */
final class FakeNetwork implements AutoCloseable {

    private final ServerSocket listener;
    private final int serverPort;
    private final List<Connection> connections = new CopyOnWriteArrayList<>();

    FakeNetwork(int serverPort) {
        this.serverPort = serverPort;
        try {
            listener = new ServerSocket(0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Thread.ofVirtual().name("fake-network").start(this::accept);
    }

    /** Where a browser finds the application through this network. */
    String baseUrl() {
        return "http://localhost:" + listener.getLocalPort();
    }

    /** How many event streams the browser has opened so far. */
    long streamsOpened() {
        return connections.stream().filter(connection -> connection.stream).count();
    }

    /** How many of them the browser holds open now, whether or not anything still passes. */
    long streamsHeldOpen() {
        return connections.stream().filter(connection -> connection.stream && !connection.closedByBrowser).count();
    }

    /** Loses every event stream open now without telling either end. */
    void loseOpenStreams() {
        connections.stream().filter(connection -> connection.stream).forEach(connection -> connection.lost = true);
    }

    private void accept() {
        while (!listener.isClosed()) {
            try {
                connect(listener.accept());
            } catch (IOException _) {
                // Closed: the test is over.
            }
        }
    }

    private void connect(Socket browser) {
        try {
            Connection connection = new Connection(browser, new Socket(InetAddress.getLoopbackAddress(), serverPort));
            connections.add(connection);
            Thread.ofVirtual().name("fake-network-up").start(connection::carryRequests);
            Thread.ofVirtual().name("fake-network-down").start(connection::carryAnswers);
        } catch (IOException _) {
            // The application is gone, and the browser finds nobody there either.
            closeQuietly(browser);
        }
    }

    @Override
    public void close() {
        closeQuietly(listener);
        connections.forEach(Connection::close);
    }

    private static void closeQuietly(Closeable end) {
        try {
            end.close();
        } catch (IOException _) {
            // Closed already.
        }
    }

    private static final class Connection {

        private final Socket browser;
        private final Socket server;
        private volatile boolean stream;
        private volatile boolean lost;
        private volatile boolean closedByBrowser;

        Connection(Socket browser, Socket server) {
            this.browser = browser;
            this.server = server;
        }

        private void carryRequests() {
            byte[] buffer = new byte[16_384];
            try {
                InputStream from = browser.getInputStream();
                OutputStream to = server.getOutputStream();
                for (int read = from.read(buffer); read >= 0; read = from.read(buffer)) {
                    // A browser sends a request's head in one piece, and never a second request before the answer.
                    if (new String(buffer, 0, read, StandardCharsets.ISO_8859_1).startsWith("GET /events ")) {
                        stream = true;
                    }
                    if (!lost) {
                        to.write(buffer, 0, read);
                    }
                }
            } catch (IOException _) {
                // One of the ends hung up.
            }
            closedByBrowser = true;
            close();
        }

        private void carryAnswers() {
            byte[] buffer = new byte[16_384];
            try {
                InputStream from = server.getInputStream();
                OutputStream to = browser.getOutputStream();
                for (int read = from.read(buffer); read >= 0; read = from.read(buffer)) {
                    if (!lost) {
                        to.write(buffer, 0, read);
                    }
                }
            } catch (IOException _) {
                // One of the ends hung up.
            }
            if (!lost) {
                close();
            }
        }

        private void close() {
            closeQuietly(browser);
            closeQuietly(server);
        }
    }
}
