package dev.andre.homecontrol.adapters.mac;

import dev.andre.homecontrol.adapters.mac.protocol.MacOptions;
import dev.andre.homecontrol.adapters.support.DurationText;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.boot.convert.DurationUnit;
import org.springframework.validation.annotation.Validated;

/**
 * {@code home-control.mac.*}. {@code livenessInterval}: how often a connected Mac is asked for a pong; no answer
 * within the request timeout means the connection is lost. A bad value fails startup instead of surfacing later as
 * a busy reconnect loop.
 */
@ConfigurationProperties("home-control.mac")
@Validated
public record MacProperties(@DefaultValue("false") boolean enabled,
                            @DefaultValue("47800") @Min(1) @Max(65535) int port,
                            @DefaultValue("3s") @DurationUnit(ChronoUnit.SECONDS) @DurationMin(nanos = 1)
                            Duration connectTimeout,
                            @DefaultValue("5s") @DurationUnit(ChronoUnit.SECONDS) @DurationMin(nanos = 1)
                            Duration requestTimeout,
                            @DefaultValue("60s") @DurationUnit(ChronoUnit.SECONDS) @DurationMin(nanos = 1)
                            Duration pairingTimeout,
                            @DefaultValue("1s") @DurationUnit(ChronoUnit.SECONDS) @DurationMin(nanos = 1)
                            Duration reconnectInitialDelay,
                            @DefaultValue("5s") @DurationUnit(ChronoUnit.SECONDS) @DurationMin(nanos = 1)
                            Duration reconnectMaxDelay,
                            @DefaultValue("15s") @DurationUnit(ChronoUnit.SECONDS) @DurationMin(nanos = 1)
                            Duration livenessInterval) {

    @ConstructorBinding
    public MacProperties {
        if (reconnectMaxDelay != null && reconnectInitialDelay != null
                && reconnectMaxDelay.compareTo(reconnectInitialDelay) < 0) {
            throw new IllegalArgumentException("home-control.mac.reconnect-max-delay ("
                    + DurationText.of(reconnectMaxDelay) + ") must not be less than"
                    + " home-control.mac.reconnect-initial-delay (" + DurationText.of(reconnectInitialDelay) + ")");
        }
    }

    /** The control connection's port and waits. */
    public MacOptions options() {
        return new MacOptions(port, connectTimeout, requestTimeout);
    }
}
