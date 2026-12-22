package dev.andre.homecontrol.testsupport;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Everything one class, or one logger, logs while this is open, at DEBUG too, for tests that say how much a session logs or that a
 * secret is in none of it. See {@link UnreachableLines} for the lines about a device that cannot be reached.
 * With a Spring context, open it in {@code @BeforeEach} or later: the first context to start in a JVM resets every logger.
 */
public final class LoggedLines extends AppenderBase<ILoggingEvent> implements AutoCloseable {

    private final Logger logger;
    private final Level levelBefore;
    private final List<ILoggingEvent> events = new CopyOnWriteArrayList<>();

    public LoggedLines(Class<?> logging) {
        this(logging.getName());
    }

    /** For a logger that is not named after a class. */
    public LoggedLines(String loggerName) {
        this.logger = (Logger) LoggerFactory.getLogger(loggerName);
        this.levelBefore = logger.getLevel();
        setContext(logger.getLoggerContext());
        start();
        logger.setLevel(Level.DEBUG);
        logger.addAppender(this);
    }

    /** The security log, by the name the guides give its logger. */
    public static LoggedLines ofTheSecurityLog() {
        return new LoggedLines("dev.andre.homecontrol.security.audit");
    }

    @Override
    protected void append(ILoggingEvent event) {
        events.add(event);
    }

    public List<String> all() {
        return events.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    public List<String> at(Level level) {
        return events.stream().filter(event -> event.getLevel() == level).map(ILoggingEvent::getFormattedMessage).toList();
    }

    @Override
    public void close() {
        logger.detachAppender(this);
        logger.setLevel(levelBefore);
        stop();
    }
}
