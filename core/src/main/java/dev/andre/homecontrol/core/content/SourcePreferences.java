package dev.andre.homecontrol.core.content;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * A household's choices about which rails and sources it wants, and which streaming services it
 * subscribes to (spec D4). Stored verbatim in {@code sources.json}'s {@code preferences} object, and read back with
 * {@link #readLeniently}, which leaves out what this release no longer accepts instead of refusing the whole object.
 *
 * <p>{@code locale}/{@code region} may be {@code null} here only while reading a stored document
 * that predates them; the app's {@code SourcePreferencesService} fills the property defaults in
 * before anyone sees a {@code SourcePreferences} with a null locale/region.
 * {@link #withLocale} always requires both to be non-null.
 */
public record SourcePreferences(List<String> railOrder, Set<String> hiddenRails, Set<String> disabledSources,
                                Map<String, Integer> refreshMinutes, String locale, String region,
                                List<String> providers) {

    private static final Pattern RAIL_KEY = Pattern.compile("^[a-z0-9][a-z0-9._-]{0,63}/[a-z0-9][a-z0-9._-]{0,63}$");
    private static final Pattern SOURCE_ID = Pattern.compile("^[a-z0-9][a-z0-9._-]{0,63}$");
    private static final Pattern REGION_PATTERN = Pattern.compile("^[A-Za-z]{2}$");
    private static final int MAX_RAIL_ORDER = 200;

    public SourcePreferences {
        railOrder = dedupeOrdered(railOrder);
        if (railOrder.size() > MAX_RAIL_ORDER) {
            throw new IllegalArgumentException("At most " + MAX_RAIL_ORDER + " rails can be ordered");
        }
        railOrder.forEach(SourcePreferences::requireRailKey);

        hiddenRails = unmodifiableOrderedSet(hiddenRails);
        hiddenRails.forEach(SourcePreferences::requireRailKey);

        disabledSources = unmodifiableOrderedSet(disabledSources);
        disabledSources.forEach(SourcePreferences::requireSourceId);

        refreshMinutes = refreshMinutes == null ? Map.of() : Map.copyOf(refreshMinutes);
        refreshMinutes.forEach((sourceId, minutes) -> {
            requireSourceId(sourceId);
            if (!isMinutes(minutes)) {
                throw new IllegalArgumentException("Refresh every 1 to 1440 minutes");
            }
        });

        if (locale != null) {
            if (!isLocale(locale)) {
                throw new IllegalArgumentException("Use a language tag such as de-DE");
            }
            locale = canonical(locale);
        }
        if (region != null) {
            if (!isRegion(region)) {
                throw new IllegalArgumentException("Use a two-letter country code such as DE");
            }
            region = region.toUpperCase(Locale.ROOT);
        }

        providers = dedupeOrdered(providers);
        providers.forEach(key -> {
            if (!isProvider(key)) {
                throw new IllegalArgumentException("Unknown streaming service " + key);
            }
        });
    }

    /**
     * What {@link #readLeniently} kept, and each value it left out, named by its field, e.g. {@code providers "hulu"}.
     */
    public record LenientRead(SourcePreferences preferences, List<String> leftOut) {

        public LenientRead {
            leftOut = List.copyOf(leftOut);
        }
    }

    /**
     * The preferences a stored document holds, leaving out each value that the constructor would refuse instead of
     * refusing them all. A release that no longer offers a streaming service, or one that accepts other intervals,
     * would otherwise make every read of a household's preferences fail until the file is edited by hand. A save still
     * goes through the constructor, so the values left out here are gone from the file once anything is saved. A
     * rail order longer than the constructor takes keeps its first rails; a locale or region left out reads as unset.
     */
    public static LenientRead readLeniently(List<String> railOrder, Collection<String> hiddenRails,
                                            Collection<String> disabledSources, Map<String, Integer> refreshMinutes,
                                            String locale, String region, List<String> providers) {
        List<String> leftOut = new ArrayList<>();
        List<String> order = kept("railOrder", railOrder, SourcePreferences::isRailKey, leftOut);
        if (order.size() > MAX_RAIL_ORDER) {
            leftOut.add("railOrder after its first " + MAX_RAIL_ORDER + " rails");
            order = order.subList(0, MAX_RAIL_ORDER);
        }
        Set<String> hidden = new LinkedHashSet<>(
                kept("hiddenRails", hiddenRails, SourcePreferences::isRailKey, leftOut));
        Set<String> disabled = new LinkedHashSet<>(
                kept("disabledSources", disabledSources, SourcePreferences::isSourceId, leftOut));
        Map<String, Integer> minutes = new LinkedHashMap<>();
        (refreshMinutes == null ? Map.<String, Integer>of() : refreshMinutes).forEach((sourceId, value) -> {
            if (isSourceId(sourceId) && isMinutes(value)) {
                minutes.put(sourceId, value);
            } else {
                leftOut.add("refreshMinutes " + quoted(sourceId) + ": " + value);
            }
        });
        SourcePreferences preferences = new SourcePreferences(order, hidden, disabled, minutes,
                keptOrUnset("locale", locale, SourcePreferences::isLocale, leftOut),
                keptOrUnset("region", region, SourcePreferences::isRegion, leftOut),
                kept("providers", providers, SourcePreferences::isProvider, leftOut));
        return new LenientRead(preferences, leftOut);
    }

    public static SourcePreferences defaults(String locale, String region) {
        return new SourcePreferences(List.of(), Set.of(), Set.of(), Map.of(), locale, region, List.of());
    }

    public SourcePreferences withRailOrder(List<String> railOrder) {
        return new SourcePreferences(railOrder, hiddenRails, disabledSources, refreshMinutes, locale, region, providers);
    }

    /**
     * Moves a rail past its nearest neighbour among the rails on offer. Every other key keeps its place, also that of
     * a source which is unavailable, disabled or not known at all because its module is off: its rails come back where
     * the household had put them. Only what a source has stopped offering is forgotten, such as the rail of a workflow
     * that was deleted or switched off while another one is on, and not while the source offers nothing at all, as it
     * may just be failing.
     *
     * <p>An order that would grow past the limit gives up its last places instead of refusing the move: first those of
     * sources not in {@code knownSources}, then those of rails not on offer, then the rest.
     *
     * @param offered the keys of the rails the available sources offer now, in source order; those of disabled sources
     *                are passed over
     * @throws IllegalArgumentException when no enabled source offers {@code railKey}
     */
    public SourcePreferences withRailMoved(String railKey, boolean up, List<String> offered,
                                           Set<String> knownSources) {
        Set<String> movable = new LinkedHashSet<>(offered);
        movable.removeIf(key -> disabledSources.contains(sourceOf(key)));
        if (!movable.contains(railKey)) {
            throw new IllegalArgumentException("No rail " + railKey);
        }
        Set<String> offering = movable.stream().map(SourcePreferences::sourceOf).collect(Collectors.toSet());
        Set<String> places = new LinkedHashSet<>(railOrder);
        places.removeIf(key -> offering.contains(sourceOf(key)) && !movable.contains(key));
        places.addAll(movable);

        List<String> order = new ArrayList<>(places);
        int step = up ? -1 : 1;
        int from = order.indexOf(railKey);
        int to = from + step;
        while (to >= 0 && to < order.size() && !movable.contains(order.get(to))) {
            to += step;
        }
        if (to >= 0 && to < order.size()) {
            Collections.swap(order, from, to);
        }
        dropLastWhileTooLong(order, key -> !knownSources.contains(sourceOf(key)));
        dropLastWhileTooLong(order, key -> !movable.contains(key));
        dropLastWhileTooLong(order, _ -> true);
        return withRailOrder(order);
    }

    private static void dropLastWhileTooLong(List<String> order, Predicate<String> dispensable) {
        for (int i = order.size() - 1; i >= 0 && order.size() > MAX_RAIL_ORDER; i--) {
            if (dispensable.test(order.get(i))) {
                order.remove(i);
            }
        }
    }

    private static String sourceOf(String railKey) {
        return railKey.substring(0, railKey.indexOf('/'));
    }

    public SourcePreferences withRailVisible(String railKey, boolean visible) {
        Set<String> next = new LinkedHashSet<>(hiddenRails);
        if (visible) {
            next.remove(railKey);
        } else {
            next.add(railKey);
        }
        return new SourcePreferences(railOrder, next, disabledSources, refreshMinutes, locale, region, providers);
    }

    public SourcePreferences withSourceEnabled(String sourceId, boolean enabled) {
        Set<String> next = new LinkedHashSet<>(disabledSources);
        if (enabled) {
            next.remove(sourceId);
        } else {
            next.add(sourceId);
        }
        return new SourcePreferences(railOrder, hiddenRails, next, refreshMinutes, locale, region, providers);
    }

    /** {@code minutesOrNull == null} removes the stored override, falling back to the source's default. */
    public SourcePreferences withRefreshMinutes(String sourceId, Integer minutesOrNull) {
        Map<String, Integer> next = new LinkedHashMap<>(refreshMinutes);
        if (minutesOrNull == null) {
            next.remove(sourceId);
        } else {
            next.put(sourceId, minutesOrNull);
        }
        return new SourcePreferences(railOrder, hiddenRails, disabledSources, next, locale, region, providers);
    }

    public SourcePreferences withLocale(String locale, String region, List<String> providers) {
        Objects.requireNonNull(locale, "locale");
        Objects.requireNonNull(region, "region");
        return new SourcePreferences(railOrder, hiddenRails, disabledSources, refreshMinutes, locale, region, providers);
    }

    private static void requireRailKey(String key) {
        if (!isRailKey(key)) {
            throw new IllegalArgumentException(
                    "A rail key must look like source/rail (lowercase, digits, '.', '_' or '-'): " + key);
        }
    }

    private static void requireSourceId(String id) {
        if (!isSourceId(id)) {
            throw new IllegalArgumentException(
                    "A source id must be lowercase letters, digits, '.', '_' or '-': " + id);
        }
    }

    private static boolean isRailKey(String key) {
        return key != null && RAIL_KEY.matcher(key).matches();
    }

    private static boolean isSourceId(String id) {
        return id != null && SOURCE_ID.matcher(id).matches();
    }

    private static boolean isMinutes(Integer minutes) {
        return minutes != null && minutes >= 1 && minutes <= 1440;
    }

    /**
     * {@code Locale.forLanguageTag} only checks BCP-47 syntax, so it happily round-trips words
     * that are not language codes at all (e.g. "english"). We additionally require the primary
     * subtag to be a real ISO 639 language code, which is what actually distinguishes "de-DE"
     * from a typo. The letter case does not matter, because the constructor keeps the {@link #canonical} one.
     */
    private static boolean isLocale(String locale) {
        String language = Locale.forLanguageTag(locale).getLanguage();
        return canonical(locale).equalsIgnoreCase(locale) && Arrays.asList(Locale.getISOLanguages()).contains(language);
    }

    private static String canonical(String locale) {
        return Locale.forLanguageTag(locale).toLanguageTag();
    }

    private static boolean isRegion(String region) {
        return REGION_PATTERN.matcher(region).matches();
    }

    private static boolean isProvider(String key) {
        return key != null && StreamingProviders.KNOWN.containsKey(key);
    }

    /** The values that pass {@code accepted}, once each and in order; each other one is named in {@code leftOut}. */
    private static List<String> kept(String field, Collection<String> values, Predicate<String> accepted,
                                     List<String> leftOut) {
        List<String> kept = new ArrayList<>();
        for (String value : new LinkedHashSet<>(values == null ? List.of() : values)) {
            if (accepted.test(value)) {
                kept.add(value);
            } else {
                leftOut.add(field + " " + quoted(value));
            }
        }
        return kept;
    }

    private static String keptOrUnset(String field, String value, Predicate<String> accepted, List<String> leftOut) {
        if (value == null || accepted.test(value)) {
            return value;
        }
        leftOut.add(field + " " + quoted(value));
        return null;
    }

    private static String quoted(String value) {
        return value == null ? "null" : "\"" + value + "\"";
    }

    private static List<String> dedupeOrdered(Collection<String> values) {
        return List.copyOf(new LinkedHashSet<>(values == null ? List.of() : values));
    }

    private static Set<String> unmodifiableOrderedSet(Collection<String> values) {
        return Collections.unmodifiableSet(new LinkedHashSet<>(values == null ? Set.of() : values));
    }
}
