package dev.andre.homecontrol.sources.jellyfin;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;

/** Which episode a series plays, against a server that knows next up as Jellyfin does. */
class JellyfinEpisodesTest {

    private static final String SERIES = "7c6b5a4f3e2d1c0b9a8f7e6d5c4b3a29";
    private static final String SPECIAL = "00c1d2e3f4051627384950a1b2c3d4e5";
    private static final String S1_E1 = "01c1d2e3f4051627384950a1b2c3d4e5";
    private static final String S1_E2 = "02c1d2e3f4051627384950a1b2c3d4e5";
    private static final String S2_E5 = "3f2a9c1e7b6d4e5f8a9b0c1d2e3f4a5b";
    private static final String S2_E6 = "5a4b3c2d1e0f49382716a5b4c3d2e1f0";

    private final JellyfinClient client = new JellyfinClient(new JellyfinProperties(true, Duration.ofSeconds(2),
            Duration.ofSeconds(5), 20, Duration.ofSeconds(30)));
    private final JellyfinEpisodes episodes = new JellyfinEpisodes(client);
    private FakeJellyfinServer fake;

    @BeforeEach
    void serveOneSeries() throws IOException {
        fake = new FakeJellyfinServer().withSeries();
    }

    @AfterEach
    void close() {
        client.close();
        fake.close();
    }

    private Optional<JellyfinPlayable.Item> next() {
        return episodes.next(new JellyfinConnection(fake.url(), "tok", "hc-test-device", FakeJellyfinServer.USER_ID),
                SERIES).map(JellyfinItemMapper::reference);
    }

    private static JellyfinPlayable.Item fromTheStart(String episodeId) {
        return new JellyfinPlayable.Item(FakeJellyfinServer.SERVER_ID, episodeId, 0);
    }

    @Test
    void theNextUpEpisodeGoesOnWhereItWasStopped() {
        assertThat(next()).contains(new JellyfinPlayable.Item(FakeJellyfinServer.SERVER_ID, S2_E5, 6_120_000_000L));

        assertThat(fake.last("GET", "/Shows/NextUp").query()).isEqualTo(Map.of(
                "userId", FakeJellyfinServer.USER_ID,
                "seriesId", SERIES,
                "limit", "1",
                "enableResumable", "true",
                "enableUserData", "true"));
        assertThat(fake.requests("GET", "/Items")).as("next up is enough").isEmpty();
    }

    @Test
    void aSeriesNotBegunStartsWithItsFirstEpisodeNotWithASpecial() {
        fake.onlyWatched();

        assertThat(next()).contains(fromTheStart(S1_E1));
    }

    /** Jellyfin puts a special in its place among the seasons once it knows when it airs. */
    @Test
    void aSpecialThatJellyfinListsAsNextUpIsTheOne() {
        fake.withSpecialsAiringBefore(1).onlyWatched();

        assertThat(next()).contains(fromTheStart(SPECIAL));

        fake.withSpecialsAiringBefore(2).onlyWatched(S1_E1);

        assertThat(next()).as("only once the season before it is watched").contains(fromTheStart(S1_E2));
    }

    /** Jellyfin lists nothing as next up after the last episode, though earlier ones were skipped. */
    @Test
    void withTheLastEpisodeWatchedItIsTheFirstUnwatchedOne() {
        fake.onlyWatched(S1_E1, S2_E6);

        assertThat(next()).contains(fromTheStart(S1_E2));
        assertThat(fake.last("GET", "/Items").query()).isEqualTo(Map.ofEntries(
                entry("userId", FakeJellyfinServer.USER_ID),
                entry("parentId", SERIES),
                entry("recursive", "true"),
                entry("includeItemTypes", "Episode"),
                entry("excludeLocationTypes", "Virtual"),
                entry("filters", "IsUnplayed"),
                entry("sortBy", "ParentIndexNumber,IndexNumber"),
                entry("sortOrder", "Ascending"),
                entry("startIndex", "0"),
                entry("limit", "100"),
                entry("enableUserData", "true")));
        assertThat(fake.requests("GET", "/Items")).hasSize(1);
    }

    /** S2:E4 is virtual: Jellyfin knows of it but the library has no file, so it never counts as unwatched. */
    @Test
    void withOnlyASpecialLeftItIsTheSpecial() {
        fake.onlyWatched(S1_E1, S1_E2, S2_E5, S2_E6);

        assertThat(next()).contains(fromTheStart(SPECIAL));
    }

    /** Jellyfin sorts the specials first, and a long-running series may have more of them than one answer holds. */
    @Test
    void moreSpecialsThanOneAnswerHoldsDoNotHideAnUnwatchedEpisode() {
        fake.withMoreEpisodes(0, 120, "Making of").onlyWatched(S1_E1, S2_E6);

        assertThat(next()).contains(fromTheStart(S1_E2));
        assertThat(fake.requests("GET", "/Items")).extracting(request -> request.query().get("startIndex"))
                .containsExactly("0", "100");
    }

    @Test
    void withMoreSpecialsLeftThanOneAnswerHoldsItIsTheFirstOfThem() {
        fake.withMoreEpisodes(0, 120, "Making of").onlyWatched(S1_E1, S1_E2, S2_E5, S2_E6);

        assertThat(next()).contains(fromTheStart(SPECIAL));
    }

    @Test
    void withEverythingWatchedItIsTheFirstEpisodeAgain() {
        fake.onlyWatched(SPECIAL, S1_E1, S1_E2, S2_E5, S2_E6);

        assertThat(next()).contains(fromTheStart(S1_E1));
        assertThat(fake.last("GET", "/Items").query()).doesNotContainKey("filters");
        assertThat(fake.requests("GET", "/Items")).hasSize(2);
    }

    @Test
    void aSeriesWithoutEpisodesHasNone() {
        fake.withoutEpisodes();

        assertThat(next()).isEmpty();
    }
}
