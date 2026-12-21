package dev.andre.homecontrol.config;

import dev.andre.homecontrol.HomeControlApplication;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.hibernate.validator.messageinterpolation.ParameterMessageInterpolator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.BindHandler;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.validation.BindValidationException;
import org.springframework.boot.context.properties.bind.validation.ValidationBindHandler;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.util.ClassUtils;
import org.springframework.validation.FieldError;
import org.springframework.validation.annotation.Validated;
import org.springframework.validation.beanvalidation.SpringValidatorAdapter;

import java.lang.reflect.ParameterizedType;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Every duration and number the application can be configured with is checked when it starts: a value that would fail
 * later, or turn a schedule into a busy loop, is refused by name. A new setting is found here by itself, so it gets a
 * constraint, or a line in {@link #ZERO_MEANS_SOMETHING} that says what its zero is for.
 */
class SettingBoundsTest {

    /** The settings that accept zero, and what it means there. None accepts a negative value. */
    private static final Map<String, String> ZERO_MEANS_SOMETHING = Map.ofEntries(
            Map.entry("home-control.ssdp.listen-port", "listens on any free port"),
            Map.entry("home-control.webos.wake-grace", "reconnects at once after a Wake-on-LAN packet"),
            Map.entry("home-control.tizen.wake-grace", "reconnects at once after a Wake-on-LAN packet"),
            Map.entry("home-control.sonos.topology-interval", "reads the groups again with every poll"),
            Map.entry("home-control.sports.calendar.max-redirects", "follows no redirect"),
            Map.entry("home-control.youtube.subscriptions-refresh", "reads the subscriptions again with every refresh"),
            Map.entry("home-control.youtube.min-refresh-spacing", "lets refreshes follow each other at once"),
            Map.entry("home-control.youtube.search-cache-ttl", "asks YouTube for every search"),
            Map.entry("home-control.tmdb.provider-cache-ttl", "asks TMDB for the providers every time"),
            Map.entry("home-control.tmdb.configuration-cache-ttl", "asks TMDB for its image server every time"));

    private static final ValidatorFactory VALIDATION = Validation.byDefaultProvider().configure()
            .messageInterpolator(new ParameterMessageInterpolator()).buildValidatorFactory();

    /** One setting that takes a duration or a number, and the {@link ConfigurationProperties} record it belongs to. */
    record Setting(String name, boolean duration, String prefix, Class<?> properties) {

        String value(int amount) {
            return duration ? amount + "s" : String.valueOf(amount);
        }

        @Override
        public String toString() {
            return name;
        }
    }

    @AfterAll
    static void close() {
        VALIDATION.close();
    }

    @ParameterizedTest
    @MethodSource("settings")
    void aNegativeValueStopsTheStartNamingItsSetting(Setting setting) {
        assertThat(refusal(setting, setting.value(-1))).contains(uniform(setting.name()));
    }

    @ParameterizedTest
    @MethodSource("settings")
    void zeroStopsTheStartNamingItsSettingUnlessItMeansSomething(Setting setting) {
        if (ZERO_MEANS_SOMETHING.containsKey(setting.name())) {
            assertThat(refusal(setting, setting.value(0))).isEmpty();
        } else {
            assertThat(refusal(setting, setting.value(0))).contains(uniform(setting.name()));
        }
    }

    @Test
    void everySettingIsFound() {
        List<String> names = settings().map(Setting::name).toList();

        assertThat(names).containsAll(ZERO_MEANS_SOMETHING.keySet())
                .contains("home-control.content.rails.tick", "home-control.content.rails.max-concurrent-fetches",
                        "home-control.content.rails.refresh-intervals.any", "home-control.content.search.timeout",
                        "home-control.security.login-window", "home-control.sports.the-sports-db.sport-durations.any")
                .doesNotHaveDuplicates();
    }

    /** What a start with {@code value} says it was refused for, in the uniform form of names; empty when it starts. */
    private static String refusal(Setting setting, String value) {
        Binder binder = new Binder(new MapConfigurationPropertySource(Map.of(setting.name(), value)));
        // As Spring Boot binds it: the constraints count only on a record that is @Validated.
        BindHandler handler = setting.properties().isAnnotationPresent(Validated.class)
                ? new ValidationBindHandler(new SpringValidatorAdapter(VALIDATION.getValidator()))
                : BindHandler.DEFAULT;
        Throwable refused = catchThrowable(() ->
                binder.bindOrCreate(setting.prefix(), Bindable.of(setting.properties()), handler));
        if (refused == null) {
            return "";
        }
        assertThat(refused).isInstanceOf(BindException.class);
        StringBuilder reasons = new StringBuilder();
        for (Throwable cause = refused; cause != null; cause = cause.getCause()) {
            if (cause instanceof BindValidationException invalid) {
                invalid.getValidationErrors().getAllErrors().stream().filter(FieldError.class::isInstance)
                        .map(FieldError.class::cast)
                        .forEach(error -> reasons.append(error.getObjectName()).append('.').append(error.getField()));
            } else if (!(cause instanceof BindException)) {
                reasons.append(cause.getMessage());
            }
        }
        return uniform(reasons.toString());
    }

    /** Names compare without case and dashes: Bean Validation says {@code connectTimeout} for connect-timeout. */
    private static String uniform(String name) {
        return name.replace("-", "").toLowerCase(Locale.ROOT);
    }

    static Stream<Setting> settings() {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(ConfigurationProperties.class));
        return scanner.findCandidateComponents(HomeControlApplication.class.getPackageName()).stream()
                .map(found -> ClassUtils.resolveClassName(found.getBeanClassName(), null))
                .flatMap(type -> {
                    String prefix = type.getAnnotation(ConfigurationProperties.class).value();
                    return settings(prefix, type, prefix, type);
                });
    }

    /** The settings of {@code type}, bound at {@code at}, and of the records inside it. */
    private static Stream<Setting> settings(String at, Class<?> type, String prefix, Class<?> properties) {
        assertThat(type).as("settings are bound into records, which this test can read").isRecord();
        return Arrays.stream(type.getRecordComponents()).flatMap(component -> {
            String name = at + "."
                    + component.getName().replaceAll("(?<=[a-z])(?=[A-Z])", "-").toLowerCase(Locale.ROOT);
            Class<?> value = component.getType();
            if (value == Duration.class || value == int.class || value == long.class) {
                return Stream.of(new Setting(name, value == Duration.class, prefix, properties));
            }
            if (value == Map.class && component.getGenericType() instanceof ParameterizedType map
                    && map.getActualTypeArguments()[1] == Duration.class) {
                return Stream.of(new Setting(name + ".any", true, prefix, properties));
            }
            return value.isRecord() ? settings(name, value, prefix, properties) : Stream.empty();
        });
    }
}
