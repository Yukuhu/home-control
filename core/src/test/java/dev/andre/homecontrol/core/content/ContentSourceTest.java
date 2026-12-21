package dev.andre.homecontrol.core.content;

import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.ContentKind;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ContentSourceTest {

    /** A source that declares only what every source must: no search, no availability check, no refresh interval. */
    private final ContentSource plain = new ContentSource() {
        @Override
        public String id() {
            return "plain";
        }

        @Override
        public String displayName() {
            return "Plain";
        }

        @Override
        public List<RailDescriptor> rails() {
            return List.of();
        }

        @Override
        public Rail rail(String railId) {
            throw new IllegalArgumentException("No such rail " + railId);
        }

        @Override
        public Optional<ContentItem> item(String itemId) {
            return Optional.empty();
        }
    };

    @Test
    void aSourceIsAvailableUnlessItSaysOtherwise() {
        assertThat(plain.available()).isTrue();
    }

    @Test
    void aSourceThatDoesNotSearchRefusesASearchByName() {
        assertThat(plain.searchable()).isFalse();
        assertThat(plain.searchOnDemand()).isFalse();
        assertThat(plain.searchNote()).isEmpty();
        assertThatThrownBy(() -> plain.search("bunny", 10))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessage("Plain cannot search");
    }

    @Test
    void aSearchHasNoDeadlineOfItsOwnByDefault() {
        assertThat(plain.searchDeadline()).isEmpty();
    }

    @Test
    void railsStayFreshForFifteenMinutesByDefault() {
        assertThat(plain.defaultRefreshInterval()).isEqualTo(Duration.ofMinutes(15));
    }

    @Test
    void aDeviceGetsOnlyAbsoluteWebArtworkAndNoBackdropByDefault() {
        assertThat(plain.deviceArtwork(withArtwork("https://img.example.org/1.jpg")))
                .contains(URI.create("https://img.example.org/1.jpg"));
        assertThat(plain.deviceArtwork(withArtwork("http://img.example.org/1.jpg"))).isPresent();
        assertThat(plain.deviceArtwork(withArtwork("/sources/plain/images/1"))).isEmpty();
        assertThat(plain.deviceArtwork(withArtwork("file:///tmp/1.jpg"))).isEmpty();
        assertThat(plain.deviceArtwork(withArtwork(null))).isEmpty();
        assertThat(plain.deviceBackdrop(withArtwork("https://img.example.org/1.jpg"))).isEmpty();
    }

    private static ContentItem withArtwork(String artwork) {
        return new ContentItem("1", "plain", ContentKind.MOVIE, "Title", null,
                artwork == null ? null : URI.create(artwork), List.of());
    }
}
