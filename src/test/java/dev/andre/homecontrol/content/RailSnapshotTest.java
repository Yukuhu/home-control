package dev.andre.homecontrol.content;

import dev.andre.homecontrol.core.content.RailDescriptor;
import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.ContentKind;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A rail's content version moves only when what the dashboard shows of it changes: its status, items or error. A
 * refresh that finds the same items, or fails for the same reason again, leaves it, so an open dashboard updates the
 * rail where it is instead of fetching and replacing it.
 */
class RailSnapshotTest {

    private static final RailDescriptor RAIL = new RailDescriptor("stub", "a", "Rail A");
    private static final Instant FIRST = Instant.parse("2026-12-21T09:00:00Z");
    private static final Instant LATER = Instant.parse("2026-12-21T09:05:00Z");

    private static ContentItem item(String id) {
        return new ContentItem(id, "stub", ContentKind.MOVIE, "Item " + id, null, null, List.of());
    }

    private static RailSnapshot ready() {
        return RailSnapshot.loading(RAIL, 1).ready(List.of(item("x"), item("y")), FIRST, 2);
    }

    @Test
    void aLoadingRailsContentIsNewWithIt() {
        assertThat(RailSnapshot.loading(RAIL, 1).contentVersion()).isEqualTo(1);
    }

    @Test
    void theRefreshingMarkerKeepsTheContentVersion() {
        RailSnapshot marked = ready().refreshing(3);

        assertThat(marked.version()).isEqualTo(3);
        assertThat(marked.contentVersion()).isEqualTo(2);
    }

    @Test
    void aRefreshThatFindsTheSameItemsKeepsTheContentVersion() {
        RailSnapshot refreshed = ready().refreshing(3).ready(List.of(item("x"), item("y")), LATER, 4);

        assertThat(refreshed.version()).isEqualTo(4);
        assertThat(refreshed.fetchedAt()).isEqualTo(LATER);
        assertThat(refreshed.contentVersion()).isEqualTo(2);
    }

    @Test
    void aRefreshThatFindsOtherItemsMovesTheContentVersion() {
        RailSnapshot refreshed = ready().refreshing(3).ready(List.of(item("y"), item("x")), LATER, 4);

        assertThat(refreshed.contentVersion()).isEqualTo(4);
    }

    @Test
    void aRefreshThatEmptiesTheRailMovesTheContentVersion() {
        RailSnapshot refreshed = ready().refreshing(3).ready(List.of(), LATER, 4);

        assertThat(refreshed.contentVersion()).isEqualTo(4);
    }

    @Test
    void theFirstLoadMovesTheContentVersionEvenWithoutItems() {
        RailSnapshot loaded = RailSnapshot.loading(RAIL, 1).refreshing(2).ready(List.of(), FIRST, 3);

        assertThat(loaded.contentVersion()).isEqualTo(3);
    }

    @Test
    void aFailureMovesTheContentVersionAndTheSameFailureAgainKeepsIt() {
        RailSnapshot failed = ready().refreshing(3).failed("Stub is down", 4);
        RailSnapshot failedAgain = failed.refreshing(5).failed("Stub is down", 6);

        assertThat(failed.contentVersion()).isEqualTo(4);
        assertThat(failedAgain.version()).isEqualTo(6);
        assertThat(failedAgain.contentVersion()).isEqualTo(4);
    }

    @Test
    void aFailureForAnotherReasonMovesTheContentVersion() {
        RailSnapshot failed = ready().failed("Stub is down", 4).failed("Stub no longer offers Rail A", 5);

        assertThat(failed.contentVersion()).isEqualTo(5);
    }

    @Test
    void aRecoveryWithTheItemsFromBeforeTheFailureMovesTheContentVersion() {
        RailSnapshot recovered = ready().failed("Stub is down", 3).ready(List.of(item("x"), item("y")), LATER, 4);

        assertThat(recovered.contentVersion()).isEqualTo(4);
    }

    @Test
    void aSnapshotMadeWithoutAContentVersionHasNewContent() {
        RailSnapshot snapshot = new RailSnapshot(RAIL, RailStatus.READY, List.of(), FIRST, null, false, 7);

        assertThat(snapshot.contentVersion()).isEqualTo(7);
    }
}
