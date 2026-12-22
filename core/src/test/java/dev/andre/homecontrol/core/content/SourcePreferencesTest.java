package dev.andre.homecontrol.core.content;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SourcePreferencesTest {

    @Test
    void defaultsAreEmptyWithTheGivenLocale() {
        SourcePreferences prefs = SourcePreferences.defaults("de-DE", "DE");

        assertThat(prefs.railOrder()).isEmpty();
        assertThat(prefs.hiddenRails()).isEmpty();
        assertThat(prefs.disabledSources()).isEmpty();
        assertThat(prefs.refreshMinutes()).isEmpty();
        assertThat(prefs.providers()).isEmpty();
        assertThat(prefs.locale()).isEqualTo("de-DE");
        assertThat(prefs.region()).isEqualTo("DE");
    }

    @Test
    void rejectsBadLocaleRegionProvidersAndIntervals() {
        SourcePreferences defaults = SourcePreferences.defaults("de-DE", "DE");

        assertThatThrownBy(() -> defaults.withRefreshMinutes("jellyfin", 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Refresh every 1 to 1440 minutes");
        assertThatThrownBy(() -> defaults.withRefreshMinutes("jellyfin", 1441))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Refresh every 1 to 1440 minutes");
        assertThat(defaults.withRefreshMinutes("jellyfin", 10).withRefreshMinutes("jellyfin", null).refreshMinutes())
                .isEmpty();

        assertThatThrownBy(() -> defaults.withLocale("english", "DE", List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Use a language tag such as de-DE");
        assertThatThrownBy(() -> defaults.withLocale("de-DE", "Germany", List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Use a two-letter country code such as DE");
        var unknownProviders = List.of("hulu");
        assertThatThrownBy(() -> defaults.withLocale("de-DE", "DE", unknownProviders))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unknown streaming service hulu");
    }

    @Test
    void dropsDuplicatesInOrderAndProviders() {
        SourcePreferences prefs = new SourcePreferences(
                List.of("jellyfin/next-up", "jellyfin/resume", "jellyfin/next-up"), Set.of(), Set.of(), null,
                "de-DE", "DE", List.of("netflix", "dazn", "netflix"));

        assertThat(prefs.railOrder()).containsExactly("jellyfin/next-up", "jellyfin/resume");
        assertThat(prefs.providers()).containsExactly("netflix", "dazn");
    }

    @Test
    void rejectsMalformedRailKeys() {
        var defaults = SourcePreferences.defaults("de-DE", "DE");
        var sourceOnly = List.of("jellyfin");
        assertThatThrownBy(() -> defaults.withRailOrder(sourceOnly))
                .isInstanceOf(IllegalArgumentException.class);
        var pathTraversal = List.of("../x");
        assertThatThrownBy(() -> defaults.withRailOrder(pathTraversal))
                .isInstanceOf(IllegalArgumentException.class);
        var tooManySegments = List.of("a/b/c");
        assertThatThrownBy(() -> defaults.withRailOrder(tooManySegments))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void showingARailOrEnablingASourceUndoesHidingAndDisabling() {
        SourcePreferences hidden = SourcePreferences.defaults("de-DE", "DE")
                .withRailVisible("jellyfin/resume", false)
                .withRailVisible("jellyfin/next-up", false)
                .withSourceEnabled("tmdb", false);

        SourcePreferences shown = hidden.withRailVisible("jellyfin/resume", true).withSourceEnabled("tmdb", true);

        assertThat(shown.hiddenRails()).containsExactly("jellyfin/next-up");
        assertThat(shown.disabledSources()).isEmpty();
        assertThat(hidden.hiddenRails()).containsExactly("jellyfin/resume", "jellyfin/next-up");
    }

    @Test
    void atMostTwoHundredRailsCanBeOrdered() {
        List<String> order = IntStream.range(0, 201).mapToObj(i -> "source/rail-" + i).toList();
        var defaults = SourcePreferences.defaults("de-DE", "DE");

        assertThatThrownBy(() -> defaults.withRailOrder(order))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("At most 200 rails can be ordered");
        assertThat(defaults.withRailOrder(order.subList(0, 200)).railOrder()).hasSize(200);
    }

    @Test
    void aRailMovesPastItsNearestOfferedNeighbourAndEveryOtherKeyKeepsItsPlace() {
        var stored = SourcePreferences.defaults("de-DE", "DE")
                .withRailOrder(List.of("tube/a", "jellyfin/resume", "sports/next", "gone/rail", "tube/b"))
                .withSourceEnabled("sports", false);
        // Jellyfin is unavailable, sports is switched off in Setup, and the module of "gone" is off altogether.
        List<String> offered = List.of("tube/a", "tube/b", "tube/new", "sports/next");
        Set<String> known = Set.of("tube", "jellyfin", "sports");

        assertThat(stored.withRailMoved("tube/b", true, offered, known).railOrder())
                .containsExactly("tube/b", "jellyfin/resume", "sports/next", "gone/rail", "tube/a", "tube/new");
        assertThat(stored.withRailMoved("tube/b", false, offered, known).railOrder())
                .containsExactly("tube/a", "jellyfin/resume", "sports/next", "gone/rail", "tube/new", "tube/b");
        assertThat(stored.withRailMoved("tube/a", true, offered, known).railOrder()).as("the first stays first")
                .containsExactly("tube/a", "jellyfin/resume", "sports/next", "gone/rail", "tube/b", "tube/new");
    }

    @Test
    void aMoveForgetsTheRailsThatASourceNoLongerOffersUnlessItOffersNoneAtAll() {
        var stored = SourcePreferences.defaults("de-DE", "DE")
                .withRailOrder(List.of("workflows/deleted", "workflows/kept", "tube/a", "tube/b"));

        assertThat(stored.withRailMoved("workflows/kept", false, List.of("workflows/kept", "tube/a", "tube/b"),
                Set.of("workflows", "tube")).railOrder()).containsExactly("tube/a", "workflows/kept", "tube/b");
        assertThat(stored.withRailMoved("tube/b", true, List.of("tube/a", "tube/b"),
                Set.of("workflows", "tube")).railOrder())
                .containsExactly("workflows/deleted", "workflows/kept", "tube/b", "tube/a");
    }

    @Test
    void aRailThatNoEnabledSourceOffersCannotBeMoved() {
        var stored = SourcePreferences.defaults("de-DE", "DE").withRailOrder(List.of("tube/a", "sports/next"))
                .withSourceEnabled("sports", false);
        List<String> offered = List.of("tube/a", "sports/next");
        Set<String> known = Set.of("tube", "sports");

        assertThatThrownBy(() -> stored.withRailMoved("sports/next", true, offered, known))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("No rail sports/next");
        assertThatThrownBy(() -> stored.withRailMoved("tube/gone", true, offered, known))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("No rail tube/gone");
    }

    /** A full order makes room for a new rail with the places that matter least, instead of refusing the move. */
    @Test
    void aMoveInAFullOrderDropsTheLastPlacesOfUnknownSourcesFirst() {
        List<String> places = new ArrayList<>(List.of("gone/first", "jellyfin/resume", "gone/last", "jellyfin/latest"));
        IntStream.range(0, 196).mapToObj(i -> "tube/rail-" + i).forEach(places::add);
        List<String> offered = new ArrayList<>(places.subList(4, 200));
        var stored = SourcePreferences.defaults("de-DE", "DE").withRailOrder(places);
        Set<String> known = Set.of("tube", "jellyfin");

        offered.add("tube/new");
        assertThat(stored.withRailMoved("tube/rail-0", true, offered, known).railOrder()).hasSize(200)
                .startsWith("gone/first", "jellyfin/resume", "jellyfin/latest", "tube/rail-0").endsWith("tube/new");

        offered.addAll(List.of("tube/newer", "tube/newest"));
        assertThat(stored.withRailMoved("tube/rail-0", true, offered, known).railOrder()).hasSize(200)
                .startsWith("jellyfin/resume", "tube/rail-0").endsWith("tube/newest");

        offered.addAll(List.of("tube/one-more", "tube/too-many"));
        assertThat(stored.withRailMoved("tube/rail-1", true, offered, known).railOrder()).hasSize(200)
                .startsWith("tube/rail-1", "tube/rail-0").endsWith("tube/one-more");
    }

    @Test
    void rejectsMalformedSourceIdsAndRailKeys() {
        var defaults = SourcePreferences.defaults("de-DE", "DE");

        assertThatThrownBy(() -> defaults.withSourceEnabled("Jellyfin!", false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("A source id must be lowercase letters");
        assertThatThrownBy(() -> defaults.withRefreshMinutes("../x", 10))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("A source id must be lowercase letters");
        var hiddenWithoutSource = Set.of("resume");
        assertThatThrownBy(() -> new SourcePreferences(List.of(), hiddenWithoutSource, Set.of(), Map.of(),
                "de-DE", "DE", List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("A rail key must look like source/rail");
    }

    @Test
    void noLocaleOrRegionIsAllowedButAnUndeterminedOrUnknownLanguageIsNot() {
        SourcePreferences unset = new SourcePreferences(null, null, null, null, null, null, null);

        assertThat(unset.locale()).isNull();
        assertThat(unset.region()).isNull();
        assertThat(unset.railOrder()).isEmpty();
        assertThat(unset.hiddenRails()).isEmpty();
        assertThat(unset.disabledSources()).isEmpty();
        assertThat(unset.providers()).isEmpty();
        var defaults = SourcePreferences.defaults("de-DE", "DE");
        assertThatThrownBy(() -> defaults.withLocale("und", "DE", List.of()))
                .hasMessage("Use a language tag such as de-DE");
        assertThatThrownBy(() -> defaults.withLocale("xx-DE", "DE", List.of()))
                .hasMessage("Use a language tag such as de-DE");
        assertThatThrownBy(() -> defaults.withLocale("de_DE", "DE", List.of()))
                .hasMessage("Use a language tag such as de-DE");
    }

    /** What a person types, or a phone's keyboard capitalises; the services are asked in the canonical form. */
    @ParameterizedTest
    @CsvSource({"en-us, us, en-US, US", "DE-de, De, de-DE, DE", "De, dE, de, DE", "zh-hant-tw, tw, zh-Hant-TW, TW",
            "pt-BR, BR, pt-BR, BR"})
    void aLanguageAndACountryAreTakenInAnyLetterCaseAndKeptInTheCanonicalOne(String locale, String region,
                                                                            String keptLocale, String keptRegion) {
        SourcePreferences saved = SourcePreferences.defaults("de-DE", "DE").withLocale(locale, region, List.of());

        assertThat(saved.locale()).isEqualTo(keptLocale);
        assertThat(saved.region()).isEqualTo(keptRegion);
        assertThat(SourcePreferences.readLeniently(List.of(), List.of(), List.of(), Map.of(), locale, region, List.of()))
                .isEqualTo(new SourcePreferences.LenientRead(
                        SourcePreferences.defaults(keptLocale, keptRegion), List.of()));
    }

    /** The first is one letter whose upper case is SS. */
    @ParameterizedTest
    @ValueSource(strings = {"\u00df", "D", "D1", ""})
    void aCountryIsStillTwoPlainLetters(String region) {
        SourcePreferences defaults = SourcePreferences.defaults("de-DE", "DE");

        assertThatThrownBy(() -> defaults.withLocale("de-DE", region, List.of()))
                .hasMessage("Use a two-letter country code such as DE");
    }

    @Test
    void aLenientReadLeavesOutWhatTheConstructorRefusesAndKeepsTheRest() {
        Map<String, Integer> minutes = new LinkedHashMap<>();
        minutes.put("jellyfin", 10);
        minutes.put("youtube", 2000);
        minutes.put("Bad Id", 5);

        SourcePreferences.LenientRead read = SourcePreferences.readLeniently(
                List.of("jellyfin/next-up", "jellyfin", "jellyfin/next-up"), List.of("tube/subs", "../x"),
                List.of("tmdb", "Jellyfin!"), minutes, "english", "Germany", List.of("netflix", "hulu", "dazn"));

        SourcePreferences kept = read.preferences();
        assertThat(kept.railOrder()).containsExactly("jellyfin/next-up");
        assertThat(kept.hiddenRails()).containsExactly("tube/subs");
        assertThat(kept.disabledSources()).containsExactly("tmdb");
        assertThat(kept.refreshMinutes()).containsExactly(Map.entry("jellyfin", 10));
        assertThat(kept.locale()).isNull();
        assertThat(kept.region()).isNull();
        assertThat(kept.providers()).containsExactly("netflix", "dazn");
        assertThat(read.leftOut()).containsExactly("railOrder \"jellyfin\"", "hiddenRails \"../x\"",
                "disabledSources \"Jellyfin!\"", "refreshMinutes \"youtube\": 2000", "refreshMinutes \"Bad Id\": 5",
                "locale \"english\"", "region \"Germany\"", "providers \"hulu\"");
    }

    @Test
    void aLenientReadOfValidPreferencesLeavesOutNothing() {
        SourcePreferences stored = SourcePreferences.defaults("de-DE", "DE")
                .withRailOrder(List.of("jellyfin/resume"))
                .withRailVisible("jellyfin/latest", false)
                .withSourceEnabled("tmdb", false)
                .withRefreshMinutes("jellyfin", 1440)
                .withLocale("en-GB", "GB", List.of("netflix"));

        SourcePreferences.LenientRead read = SourcePreferences.readLeniently(stored.railOrder(),
                stored.hiddenRails(), stored.disabledSources(), stored.refreshMinutes(), stored.locale(),
                stored.region(), stored.providers());

        assertThat(read.preferences()).isEqualTo(stored);
        assertThat(read.leftOut()).isEmpty();
        assertThat(SourcePreferences.readLeniently(null, null, null, null, null, null, null).preferences())
                .isEqualTo(new SourcePreferences(null, null, null, null, null, null, null));
    }

    @Test
    void aLenientReadKeepsTheFirstTwoHundredRailsOfALongerOrder() {
        List<String> order = IntStream.range(0, 201).mapToObj(i -> "source/rail-" + i).toList();

        SourcePreferences.LenientRead read = SourcePreferences.readLeniently(order, Set.of(), Set.of(), Map.of(),
                "de-DE", "DE", List.of());

        assertThat(read.preferences().railOrder()).containsExactlyElementsOf(order.subList(0, 200));
        assertThat(read.leftOut()).containsExactly("railOrder after its first 200 rails");
    }

    @Test
    void withersReturnCopies() {
        SourcePreferences prefs = SourcePreferences.defaults("de-DE", "DE")
                .withRailOrder(List.of("jellyfin/resume"))
                .withRailVisible("jellyfin/resume", false)
                .withSourceEnabled("jellyfin", false)
                .withRefreshMinutes("jellyfin", 10);

        var railOrder = prefs.railOrder();
        assertThatThrownBy(() -> railOrder.add("x")).isInstanceOf(UnsupportedOperationException.class);
        var hiddenRails = prefs.hiddenRails();
        assertThatThrownBy(() -> hiddenRails.add("x")).isInstanceOf(UnsupportedOperationException.class);
        var disabledSources = prefs.disabledSources();
        assertThatThrownBy(() -> disabledSources.add("x")).isInstanceOf(UnsupportedOperationException.class);
        var refreshMinutes = prefs.refreshMinutes();
        assertThatThrownBy(() -> refreshMinutes.put("x", 1)).isInstanceOf(UnsupportedOperationException.class);
        var providers = prefs.providers();
        assertThatThrownBy(() -> providers.add("x")).isInstanceOf(UnsupportedOperationException.class);
    }
}
