package dev.andre.homecontrol.sources.tmdb;

import jakarta.validation.constraints.Positive;
import java.time.temporal.ChronoUnit;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.boot.convert.DurationUnit;
import org.springframework.validation.annotation.Validated;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;

@ConfigurationProperties("home-control.tmdb")
@Validated
public record TmdbProperties(@DefaultValue("true") boolean enabled,
                             @DefaultValue("https://api.themoviedb.org/3") URI apiBaseUrl,
                             URI imageBaseUrl,
                             @DefaultValue("5s") @DurationUnit(ChronoUnit.SECONDS) @DurationMin(nanos = 1)
                             Duration connectTimeout,
                             @DefaultValue("10s") @DurationUnit(ChronoUnit.SECONDS) @DurationMin(nanos = 1)
                             Duration requestTimeout,
                             @DefaultValue("20") @Positive int railSize,
                             @DefaultValue("40") @Positive int trendingCandidates,
                             @DefaultValue("24h") @DurationMin(nanos = 0) Duration providerCacheTtl,
                             @DefaultValue("24h") @DurationMin(nanos = 0) Duration configurationCacheTtl,
                             Map<String, List<Integer>> providerIds,
                             @DefaultValue("false") boolean allowLoopback) {

    public static final Map<String, List<Integer>> DEFAULT_PROVIDER_IDS =
            Map.of("netflix", List.of(8, 1796), "primevideo", List.of(9, 119, 2100));

    public TmdbProperties {
        providerIds = providerIds == null || providerIds.isEmpty() ? DEFAULT_PROVIDER_IDS : Map.copyOf(providerIds);
        if (imageBaseUrl != null && imageBaseUrl.toString().isBlank()) {
            imageBaseUrl = null;
        }
    }
}
