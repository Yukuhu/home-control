package dev.andre.homecontrol.core.playback;

import dev.andre.homecontrol.core.Action;
import dev.andre.homecontrol.core.Capability;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class RouteTest {

    @Test
    void titleLinksOpenInTheApp() {
        Route route = new Route.OpenAppLink(URI.create("https://www.netflix.com/title/80057281"), "netflix");

        assertThat(route.describe()).isEqualTo("Open in the Netflix app");
    }

    @ParameterizedTest
    @CsvSource({
            "https://www.netflix.com/browse, netflix, Open the Netflix app (not this title)",
            "https://app.primevideo.com/, primevideo, Open the Prime Video app (not this title)",
            "https://www.dazn.com/, dazn, Open the DAZN app (not this title)"
    })
    void appHomeLinksSayTheyDoNotOpenTheTitle(String uri, String service, String description) {
        Route route = new Route.OpenAppLink(URI.create(uri), service);

        assertThat(route.describe()).isEqualTo(description);
    }

    @Test
    void webLinksNameTheHost() {
        Route route = new Route.OpenAppLink(URI.create("https://example.org/a"), "web");

        assertThat(route.describe()).isEqualTo("Open example.org on the device");
    }

    /** Only the source knows whether its receiver goes on somewhere; every other route starts at the beginning. */
    @Test
    void aMessageToAReceiverCarriesWhetherItResumes() {
        Action.CastMessage message = new Action.CastMessage("F007D354", "urn:x-cast:com.connectsdk", Map.of());
        RouteStrategy strategy = RouteStrategies.castMessage();

        assertThat(strategy.route(itemPlaying(new PlayableRef.CastMessage(message, "the Jellyfin receiver", true)),
                Set.of(Capability.CAST_RECEIVER))).get().matches(Route::resumes);
        assertThat(strategy.route(itemPlaying(new PlayableRef.CastMessage(message, "the Jellyfin receiver")),
                Set.of(Capability.CAST_RECEIVER))).get().matches(route -> !route.resumes());
        assertThat(new Route.CastMessage(message, "the Jellyfin receiver").resumes()).isFalse();
        assertThat(new Route.Cast("CC1AD845", Map.of()).resumes()).isFalse();
    }

    private static ContentItem itemPlaying(PlayableRef ref) {
        return new ContentItem("x", "test", ContentKind.VIDEO, "Title", null, null, List.of(ref));
    }
}
