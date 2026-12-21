package dev.andre.homecontrol.core.playback;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AppLinksTest {

    @ParameterizedTest
    @CsvSource({
            "https://www.youtube.com/watch?v=abc, youtube",
            "https://youtu.be/abc, youtube",
            "https://m.youtube.com/watch?v=abc, youtube",
            "https://www.netflix.com/title/80057281, netflix",
            "https://app.primevideo.com/detail?gti=amzn1.dv.gti.1, primevideo",
            "https://www.amazon.de/gp/video/detail/B08XYZ, primevideo",
            "https://www.amazon.co.uk/gp/video/detail/B08XYZ, primevideo",
            "https://www.dazn.com/de-DE/home, dazn",
            "https://example.org/anything, web",
            "https://notyoutube.com/watch?v=abc, web",
            "https://www.notnetflix.com/title/1, web",
            "https://amazon.evil.example/gp/video/detail/B08XYZ, web",
            "https://notamazon.de/gp/video/detail/B08XYZ, web",
    })
    void detectsTheServiceFromTheHost(String url, String service) {
        ContentItem item = AppLinks.fromUrl(url);

        assertThat(item.playables()).singleElement()
                .isEqualTo(new PlayableRef.AppLink(URI.create(url), service));
        assertThat(item.sourceId()).isEqualTo("manual");
        assertThat(item.kind()).isEqualTo(ContentKind.VIDEO);
        assertThat(item.title()).isEqualTo(URI.create(url).getHost());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ftp://x/y", "not a url", "", "   ", "javascript:alert(1)", "file:///etc/passwd",
            "intent://x#Intent;end", "//example.org/a", "http:opaque"})
    void rejectsAnythingThatIsNotAnHttpUrl(String url) {
        assertThatThrownBy(() -> AppLinks.fromUrl(url)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsALinkLongerThan2048Characters() {
        String prefix = "https://example.org/";
        String atTheLimit = prefix + "a".repeat(2048 - prefix.length());

        assertThat(AppLinks.fromUrl(atTheLimit).playables()).hasSize(1);
        assertThatThrownBy(() -> AppLinks.fromUrl(atTheLimit + "a"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("That link is too long");
    }

    @Test
    void rejectsAMissingLink() {
        assertThatThrownBy(() -> AppLinks.fromUrl(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aDirectMediaLinkAlsoCarriesAStreamUrlAndItsFileNameAsTitle() {
        String url = "https://media.example.org/films/Big%20Buck%20Bunny.MP4?token=1";

        ContentItem item = AppLinks.fromUrl(url);

        assertThat(item.playables()).containsExactly(
                new PlayableRef.AppLink(URI.create(url), "web"),
                new PlayableRef.StreamUrl(URI.create(url), "video/mp4"));
        assertThat(item.title()).isEqualTo("Big Buck Bunny.MP4");
        assertThat(item.kind()).isEqualTo(ContentKind.VIDEO);
    }

    @ParameterizedTest
    @CsvSource({
            // a literal plus stays a plus instead of turning into a space
            "https://media.example.org/films/Big+Buck+Bunny.mp4, Big+Buck+Bunny.mp4",
            // literal non-ASCII characters are kept instead of turning into mojibake
            "https://media.example.org/films/Bücherei.mp4, Bücherei.mp4",
            // a percent-encoded non-ASCII name decodes as UTF-8
            "https://media.example.org/films/%C3%BCber.mp4, über.mp4"
    })
    void theTitleIsTheDecodedFileName(String url, String title) {
        ContentItem item = AppLinks.fromUrl(url);

        assertThat(item.title()).isEqualTo(title);
    }

    @Test
    void aMalformedPercentEscapeInAUrlIsRejectedWithAGenericMessage() {
        // java.net.URI's own parser already refuses a raw "%" that is not a valid escape pair,
        // so fromUrl never even reaches fileName() with one — and the message stays generic
        // rather than leaking java.net.URI's "Malformed escape pair at index …" detail.
        assertThatThrownBy(() -> AppLinks.fromUrl("https://media.example.org/films/100%GG.mp4"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("That is not a valid link");
    }

    @Test
    void aMalformedPercentEscapeInAFileNameIsKeptLiterallyInsteadOfThrowing() {
        // fileName() is package-visible (like mediaTypeOf/serviceOf) precisely so this — a
        // defensive case java.net.URI already forecloses when the path comes from a pasted
        // URL — stays covered for any other caller that hands it a raw path directly.
        assertThat(AppLinks.fileName("100%GG.mp4")).isEqualTo("100%GG.mp4");
    }

    @Test
    void anAudioLinkIsATrack() {
        ContentItem item = AppLinks.fromUrl("http://nas.local/music/song.flac");

        assertThat(item.playables()).contains(new PlayableRef.StreamUrl(URI.create("http://nas.local/music/song.flac"), "audio/flac"));
        assertThat(item.kind()).isEqualTo(ContentKind.TRACK);
    }

    @Test
    void aPageLinkHasNoStream() {
        assertThat(AppLinks.fromUrl("https://www.youtube.com/watch?v=abc").playables()).singleElement()
                .isInstanceOf(PlayableRef.AppLink.class);
    }

    @Test
    void aMediaLinkPlaysAsAnAppLinkAndAsAStream() {
        URI radio = URI.create("https://radio.example/live.mp3?bitrate=320");

        assertThat(AppLinks.playables(radio)).containsExactly(
                new PlayableRef.AppLink(radio, "web"), new PlayableRef.StreamUrl(radio, "audio/mpeg"));
        assertThat(AppLinks.kindOf(radio)).isEqualTo(ContentKind.TRACK);
    }

    @ParameterizedTest
    @CsvSource({
            "https://media.example.org/films/bunny.mp4, 2",
            "https://media.example.org/live/index.m3u8, 2",
            // Only the path counts, not a query, a host or the name of a folder.
            "https://media.example.org/player?file=song.mp3, 1",
            "https://files.mp3, 1",
            "https://media.example.org/album.flac/cover, 1",
            "https://www.netflix.com/title/80057281, 1",
    })
    void everyOtherLinkIsAVideo(String url, int playables) {
        assertThat(AppLinks.playables(URI.create(url))).hasSize(playables);
        assertThat(AppLinks.kindOf(URI.create(url))).isEqualTo(ContentKind.VIDEO);
    }

    @Test
    void aServiceLinkPlaysAsItsCanonicalAppLinkOnly() {
        assertThat(AppLinks.playables(URI.create("https://www.netflix.com/de/title/80057281?s=a"))).containsExactly(
                new PlayableRef.AppLink(URI.create("https://www.netflix.com/title/80057281"), "netflix"));
    }

    @Test
    void pastedLinksAreCanonicalised() {
        String url = "https://www.netflix.com/de/title/80057281?s=a";

        ContentItem item = AppLinks.fromUrl(url);

        assertThat(item.playables()).containsExactly(
                new PlayableRef.AppLink(URI.create("https://www.netflix.com/title/80057281"), "netflix"));
        assertThat(item.title()).isEqualTo("www.netflix.com");
        assertThat(item.id()).isEqualTo("link:" + url);
    }

    @Test
    void parseHttpUrlAcceptsHttpAndHttps() {
        assertThat(AppLinks.parseHttpUrl("HTTPS://Example.org/a")).isEqualTo(URI.create("HTTPS://Example.org/a"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ftp://x/y", "not a url", "", "   ", "javascript:alert(1)", "file:///etc/passwd",
            "intent://x#Intent;end", "//example.org/a", "http:opaque"})
    void parseHttpUrlRejectsTheSameInputsAsFromUrl(String url) {
        assertThatThrownBy(() -> AppLinks.parseHttpUrl(url)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void escapesAreDecodedWhateverTheCaseOfTheirHexDigits() {
        assertThat(AppLinks.fileName("/a/b%c3%a4r%2Bx.mp4")).isEqualTo("bär+x.mp4");
        assertThat(AppLinks.fileName("/a/B%C3%84R%2bX.mp4")).isEqualTo("BÄR+X.mp4");
        // An escape cut off by the end of the name, or with one hex digit, is kept as written.
        assertThat(AppLinks.fileName("/a/end%4")).isEqualTo("end%4");
        assertThat(AppLinks.fileName("/a/x%4G.mp4")).isEqualTo("x%4G.mp4");
        assertThat(AppLinks.fileName("/a/x%G4.mp4")).isEqualTo("x%G4.mp4");
    }

    @Test
    void noPathMeansNoMediaType() {
        assertThat(AppLinks.mediaTypeOf(null)).isEmpty();
        assertThat(AppLinks.mediaTypeOf("/watch")).isEmpty();
    }

    @Test
    void anAmazonLinkIsPrimeVideoOnlyForItsVideoPages() {
        assertThat(AppLinks.serviceOf("www.amazon.de", "/gp/video/detail/B0ABC")).isEqualTo("primevideo");
        assertThat(AppLinks.serviceOf("www.amazon.de", "/dp/B0ABC")).isEqualTo("web");
        assertThat(AppLinks.serviceOf("www.amazon.de", null)).isEqualTo("web");
    }
}
