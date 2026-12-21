package dev.andre.homecontrol.sources.workflows;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties("home-control.workflows")
public record WorkflowProperties(@DefaultValue("true") boolean enabled,
                                 @DefaultValue("false") boolean allowLoopback,
                                 @DefaultValue("5s") Duration connectTimeout,
                                 @DefaultValue("10s") Duration requestTimeout,
                                 @DefaultValue("8") int maxConcurrentFetches,
                                 @DefaultValue("8") int maxConcurrentPlayFetches,
                                 @DefaultValue("2097152") int maxBytes,
                                 @DefaultValue("3") int maxRedirects,
                                 @DefaultValue("20s") Duration playTimeout,
                                 @DefaultValue("60s") Duration refreshTimeout) {
    @ConstructorBinding
    public WorkflowProperties {
        positive("connect-timeout", connectTimeout);
        positive("request-timeout", requestTimeout);
        positive("play-timeout", playTimeout);
        positive("refresh-timeout", refreshTimeout);
        positive("max-concurrent-fetches", maxConcurrentFetches);
        positive("max-concurrent-play-fetches", maxConcurrentPlayFetches);
        positive("max-bytes", maxBytes);
        positive("max-redirects", maxRedirects);
        if (maxBytes == Integer.MAX_VALUE) {
            throw refused("max-bytes");
        }
    }

    /** The settings without Play's own slots and the run deadlines, which take their defaults. */
    public WorkflowProperties(boolean enabled, boolean allowLoopback, Duration connectTimeout, Duration requestTimeout,
                              int maxConcurrentFetches, int maxBytes, int maxRedirects) {
        this(enabled, allowLoopback, connectTimeout, requestTimeout, maxConcurrentFetches, 8, maxBytes, maxRedirects,
                Duration.ofSeconds(20), Duration.ofSeconds(60));
    }

    private static void positive(String setting, int value) {
        if (value <= 0) {
            throw refused(setting);
        }
    }

    private static void positive(String setting, Duration value) {
        try {
            if (value == null || value.toNanos() <= 0) {
                throw refused(setting);
            }
        } catch (ArithmeticException _) {
            throw refused(setting);
        }
    }

    private static IllegalArgumentException refused(String setting) {
        return new IllegalArgumentException("home-control.workflows." + setting + " must be positive and finite");
    }
}
