package dev.andre.homecontrol.testsupport;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.awaitility.Awaitility.await;

/**
 * What a session logs about not reaching one device. While this is open the session's logger is at DEBUG, as a user
 * would set it with {@code LOGGING_LEVEL_…}, so the retries show too. Open it before the device goes away.
 */
public final class UnreachableLines extends AppenderBase<ILoggingEvent> implements AutoCloseable {

    private final Logger logger;
    private final Level levelBefore;
    private final String deviceId;
    private final List<ILoggingEvent> events = new CopyOnWriteArrayList<>();

    /** Reads the logger of {@code session}, where other tests' devices may log too: only {@code deviceId}'s count. */
    public UnreachableLines(Class<?> session, String deviceId) {
        this.logger = (Logger) LoggerFactory.getLogger(session);
        this.levelBefore = logger.getLevel();
        this.deviceId = deviceId;
        setContext(logger.getLoggerContext());
        start();
        logger.setLevel(Level.DEBUG);
        logger.addAppender(this);
    }

    @Override
    protected void append(ILoggingEvent event) {
        events.add(event);
    }

    /** The lines at {@code level} so far, without their prefix. */
    public List<String> at(Level level) {
        return events.stream()
                .filter(event -> event.getLevel() == level)
                .map(ILoggingEvent::getFormattedMessage)
                .filter(line -> line.startsWith("Cannot reach ") && line.contains("(" + deviceId + ")"))
                .toList();
    }

    /** Waits until two attempts to reach the device failed and said so at DEBUG. */
    public void awaitTwoRetries() {
        await().atMost(Duration.ofSeconds(10)).until(() -> at(Level.DEBUG).size() >= 2);
    }

    @Override
    public void close() {
        logger.detachAppender(this);
        logger.setLevel(levelBefore);
        stop();
    }
}
