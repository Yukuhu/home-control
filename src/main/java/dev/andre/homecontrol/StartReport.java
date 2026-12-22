package dev.andre.homecontrol;

import dev.andre.homecontrol.config.ModuleReport;
import dev.andre.homecontrol.discovery.ssdp.SsdpDiscovery;
import dev.andre.homecontrol.storage.DataDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.Locale;
import java.util.Optional;

/**
 * Says once, in one line, what the app runs on, where its data is and what it listens to: the questions every bug
 * report starts with. mDNS and the reasons for each module's switch have lines of their own.
 */
public class StartReport {

    private static final Logger log = LoggerFactory.getLogger(StartReport.class);

    private final Environment environment;
    private final DataDirectory data;
    private final SsdpDiscovery ssdp;

    StartReport(Environment environment, DataDirectory data, SsdpDiscovery ssdp) {
        this.environment = environment;
        this.data = data;
        this.ssdp = ssdp;
    }

    /** Without an order of its own it comes after {@link SsdpDiscovery#start}, which opens the sockets it names. */
    @EventListener(ApplicationReadyEvent.class)
    public void logStart() {
        if (log.isInfoEnabled()) {
            log.info("{}", describe());
        }
    }

    String describe() {
        Runtime runtime = Runtime.getRuntime();
        // Only the packaged jar's manifest carries the version.
        String version = Optional.ofNullable(StartReport.class.getPackage().getImplementationVersion())
                .orElse("(development build)");
        return "Home Control " + version + " on Java " + Runtime.version()
                + ": heap up to " + runtime.maxMemory() / (1024 * 1024) + " MiB, CPUs: "
                + runtime.availableProcessors() + ", time zone " + ZoneId.systemDefault()
                + ", data in " + data.path().toAbsolutePath() + " (" + freeSpace(data.path()) + "), " + ssdp.describe()
                + ", modules on: " + String.join(", ", ModuleReport.on(environment));
    }

    private static String freeSpace(Path directory) {
        try {
            long bytes = Files.getFileStore(directory).getUsableSpace();
            return String.format(Locale.ROOT, "%.1f GiB free", bytes / (double) (1L << 30));
        } catch (IOException _) {
            return "free space unknown";
        }
    }
}
