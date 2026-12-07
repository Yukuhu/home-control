package dev.andre.homecontrol.adapters.mac.protocol;

import dev.andre.homecontrol.testsupport.Fixtures;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class MacMessagesTest {

    private static final String KEY = "9f2c4e6a8b0d1f3e5a7c9b1d3f5e7a9c0b2d4f6e8a1c3e5b7d9f0a2c4e6b8d0f";

    private static JsonNode tree(String json) {
        return MacMessages.JSON.readTree(json);
    }

    private static String fixture(String name) throws IOException {
        return Fixtures.read("mac/v1/" + name);
    }

    @Test
    void helloForAPairedMacMatchesTheFixture() throws IOException {
        String sent = MacMessages.hello(new Hello("0.42.0", List.of(Hello.FEATURE_CONTROL), "Living Room Mac", KEY));

        assertThat(tree(sent)).isEqualTo(tree(fixture("hello-paired.json")));
    }

    @Test
    void helloForPairingHasNoClientKey() throws IOException {
        String sent = MacMessages.hello(new Hello("0.42.0", List.of(Hello.FEATURE_CONTROL), "Living Room Mac", null));

        assertThat(tree(sent)).isEqualTo(tree(fixture("hello-pairing.json")));
        assertThat(tree(sent).has("clientKey")).isFalse();
    }

    @Test
    void keyOpenLinkAndPingMatchTheirFixtures() throws IOException {
        assertThat(tree(MacMessages.key("DPAD_UP", "short"))).isEqualTo(tree(fixture("key.json")));
        assertThat(tree(MacMessages.openLink("https://www.youtube.com/watch?v=aqz-KE-bpKQ")))
                .isEqualTo(tree(fixture("open-link.json")));
        assertThat(tree(MacMessages.ping(7))).isEqualTo(tree(fixture("ping.json")));
    }

    @Test
    void readsEveryMessageTheMacSends() throws IOException {
        assertThat(MacMessages.parse(fixture("pair-prompt.json")))
                .isEqualTo(new MacInbound.PairPrompt("Mac Media Center"));
        assertThat(MacMessages.parse(fixture("paired.json")))
                .isEqualTo(new MacInbound.PairedMessage(new Paired(KEY, "Mac Media Center")));
        assertThat(MacMessages.parse(fixture("rejected-declined.json")))
                .isEqualTo(new MacInbound.Rejected("declined", "Pairing was declined on the Mac."));
        assertThat(MacMessages.parse(fixture("rejected-unpaired.json")))
                .isEqualTo(new MacInbound.Rejected("unpaired", "This Mac is not paired with this Home Control."));
        assertThat(MacMessages.parse(fixture("rejected-busy.json")))
                .isEqualTo(new MacInbound.Rejected("busy", "The Mac is already showing a pairing request."));
        assertThat(MacMessages.parse(fixture("rejected-timed-out.json")))
                .isEqualTo(new MacInbound.Rejected("timedOut", "Nobody answered the pairing request on the Mac."));
        assertThat(MacMessages.parse(fixture("welcome.json")))
                .isEqualTo(new MacInbound.WelcomeMessage(
                        new Welcome(1, "0.1.0", "Mac Media Center", List.of("control.v1"))));
        assertThat(MacMessages.parse(fixture("state-full.json")))
                .isEqualTo(new MacInbound.StateMessage(new MacState("youtube", true,
                        new MacNowPlaying("Big Buck Bunny", "playing", 12.5, 596.0))));
        assertThat(MacMessages.parse(fixture("state-minimal.json")))
                .isEqualTo(new MacInbound.StateMessage(new MacState(null, false, null)));
        assertThat(MacMessages.parse(fixture("pong.json"))).isEqualTo(new MacInbound.Pong(7));
    }

    @Test
    void aStateFromANewerMacIsReadTolerantly() throws IOException {
        assertThat(MacMessages.parse(fixture("state-newer-mac.json")))
                .isEqualTo(new MacInbound.StateMessage(new MacState("netflix", true,
                        new MacNowPlaying("Some Title", "scrubbing", 1.0, 2.0))));
        assertThat(MacMessages.parse("""
                {"type":"state","currentApp":"youtube","power":"on",
                 "nowPlaying":{"state":"playing","position":12,"duration":596}}"""))
                .isEqualTo(new MacInbound.StateMessage(new MacState("youtube", true,
                        new MacNowPlaying(null, "playing", 12.0, 596.0))));
    }

    @Test
    void aNonFiniteNumberReadsAsNull() {
        assertThat(MacMessages.parse("""
                {"type":"state","power":"on","nowPlaying":{"state":"playing","position":1e999,"duration":"x"}}"""))
                .isEqualTo(new MacInbound.StateMessage(new MacState(null, true,
                        new MacNowPlaying(null, "playing", null, null))));
    }

    @Test
    void aHugeIntegerReadsAsNullAndKeepsTheRestOfTheState() {
        assertThat(MacMessages.parse("{\"type\":\"state\",\"currentApp\":\"youtube\",\"power\":\"on\","
                + "\"nowPlaying\":{\"state\":\"playing\",\"position\":1" + "0".repeat(400) + ",\"duration\":5}}"))
                .isEqualTo(new MacInbound.StateMessage(new MacState("youtube", true,
                        new MacNowPlaying(null, "playing", null, 5.0))));
    }

    @Test
    void aPongIdIsAWholeNumberThatFits() {
        assertThat(MacMessages.parse("{\"type\":\"pong\",\"id\":99999999999999999999}"))
                .isInstanceOf(MacInbound.Ignored.class);
        assertThat(MacMessages.parse("{\"type\":\"pong\",\"id\":7.0}")).isEqualTo(new MacInbound.Pong(7));
        assertThat(MacMessages.parse("{\"type\":\"pong\",\"id\":7.5}")).isInstanceOf(MacInbound.Ignored.class);
    }

    @Test
    void unknownTypesAndGarbageAreIgnored() throws IOException {
        assertThat(MacMessages.parse(fixture("unknown-type.json"))).isInstanceOf(MacInbound.Ignored.class);
        assertThat(MacMessages.parse("not json")).isInstanceOf(MacInbound.Ignored.class);
        assertThat(MacMessages.parse("[1,2]")).isInstanceOf(MacInbound.Ignored.class);
        assertThat(MacMessages.parse("{\"no\":\"type\"}")).isInstanceOf(MacInbound.Ignored.class);
        assertThat(MacMessages.parse("{\"type\":5}")).isInstanceOf(MacInbound.Ignored.class);
    }

    @Test
    void neitherRecordPrintsTheClientKey() {
        assertThat(new Hello("0.42.0", List.of(Hello.FEATURE_CONTROL), "Living Room Mac", KEY).toString())
                .doesNotContain(KEY);
        assertThat(new Paired(KEY, "Mac Media Center").toString()).doesNotContain(KEY);
    }
}
