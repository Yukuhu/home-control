package dev.andre.homecontrol.adapters.mac.protocol;

import dev.andre.homecontrol.testsupport.Fixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.time.Instant;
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

    private static final String ITEM = "a1b2c3d4e5f60718293a4b5c6d7e8f90";

    @Test
    void theRowsMatchTheirFixtures() throws IOException {
        MacFeedRail resume = new MacFeedRail("jellyfin.resume", "Continue watching", "ready", null, "jellyfin", List.of(
                new MacFeedTile("jellyfin", ITEM, "episode", "The Long Way Home", "S2 E4 · Harbour Lights",
                        "http://jf.local:8096/Items/" + ITEM + "/Images/Primary",
                        "http://jf.local:8096/Items/" + ITEM + "/Images/Backdrop", 0.62, null, null, "Jellyfin",
                        "maybe", null)));
        MacFeedRail live = new MacFeedRail("live.today", "Live today", "ready", null, null, List.of(
                new MacFeedTile("sport", "match-2026-12-10-1930", "live", "Home Team – Away Team", "League match",
                        "https://images.example.org/match-1930.jpg", null, null,
                        Instant.parse("2026-12-10T19:30:00Z"), Instant.parse("2026-12-10T21:30:00Z"), "Sport", "yes",
                        "startPage")));
        MacFeedRail loading = new MacFeedRail("youtube.new", "New on YouTube", "loading", null, null, List.of());

        assertThat(tree(MacMessages.feedSnapshot(7, List.of(resume, live, loading))))
                .isEqualTo(tree(fixture("feed-snapshot.json")));
        MacFeedRail failed = new MacFeedRail("youtube.new", "New on YouTube", "failed", "YouTube did not answer.", null,
                List.of());
        assertThat(tree(MacMessages.feedRail(7, failed))).isEqualTo(tree(fixture("feed-rail.json")));
    }

    @Test
    void theAnswersMatchTheirFixtures() throws IOException {
        assertThat(tree(MacMessages.answer(MacAnswer.PlayResult.played(4, "jellyfin-session", "Jellyfin"))))
                .isEqualTo(tree(fixture("play-result-ok.json")));
        assertThat(tree(MacMessages.answer(
                MacAnswer.PlayResult.failed(4, "notPlayableHere", "This Mac can't play this stream."))))
                .isEqualTo(tree(fixture("play-result-failed.json")));
        assertThat(tree(MacMessages.answer(
                new MacAnswer.PreviewResult(5, "yes", "jellyfin-session", "Resumes in Jellyfin on the Mac"))))
                .isEqualTo(tree(fixture("preview-result.json")));
        assertThat(tree(MacMessages.answer(MacAnswer.RefreshResult.done(6))))
                .isEqualTo(tree(fixture("refresh-result-ok.json")));
        assertThat(tree(MacMessages.answer(
                MacAnswer.RefreshResult.failed(6, "unreachable", "Jellyfin did not answer."))))
                .isEqualTo(tree(fixture("refresh-result-failed.json")));
    }

    @Test
    void readsTheMacsRequests() throws IOException {
        assertThat(MacMessages.parse(fixture("play.json")))
                .isEqualTo(new MacInbound.RequestMessage(new MacRequest.Play(4, "jellyfin", ITEM, false)));
        assertThat(MacMessages.parse(fixture("preview.json")))
                .isEqualTo(new MacInbound.RequestMessage(new MacRequest.Preview(5, "jellyfin", ITEM)));
        assertThat(MacMessages.parse(fixture("refresh.json")))
                .isEqualTo(new MacInbound.RequestMessage(new MacRequest.Refresh(6, "jellyfin", "jellyfin.resume")));
        assertThat(MacMessages.parse("{\"type\":\"play\",\"id\":8,\"source\":\"youtube\",\"item\":\"v1\",\"from\":\"start\"}"))
                .isEqualTo(new MacInbound.RequestMessage(new MacRequest.Play(8, "youtube", "v1", true)));
        // A request that breaks protocol v1's rules is ignored: the Mac times out waiting for its answer.
        for (String broken : List.of(
                "{\"type\":\"play\",\"source\":\"youtube\",\"item\":\"v1\"}",
                "{\"type\":\"play\",\"id\":1.5,\"source\":\"youtube\",\"item\":\"v1\"}",
                "{\"type\":\"play\",\"id\":1,\"source\":\"You Tube\",\"item\":\"v1\"}",
                "{\"type\":\"preview\",\"id\":1,\"source\":\"youtube\",\"item\":\"\"}",
                "{\"type\":\"preview\",\"id\":1,\"source\":\"youtube\",\"item\":\"" + "x".repeat(257) + "\"}",
                "{\"type\":\"refresh\",\"id\":1,\"source\":\"youtube\",\"rail\":\"a b\"}",
                "{\"type\":\"refresh\",\"id\":1,\"source\":\"youtube\"}")) {
            assertThat(MacMessages.parse(broken)).as(broken).isInstanceOf(MacInbound.Ignored.class);
        }
    }

    @Test
    void aRequestNamesNeitherItsItemNorItsRowsContents() {
        assertThat(new MacRequest.Play(4, "jellyfin", ITEM, true)).hasToString("Play[id=4, source=jellyfin, from the start]");
        assertThat(new MacRequest.Preview(5, "jellyfin", ITEM).toString()).doesNotContain(ITEM);
    }

    @Test
    void writesTheJellyfinServerAndTheApprovalsAnswersAsTheFixturesSpellThem() throws IOException {
        assertThat(tree(MacMessages.jellyfin("http://jf.local:8096", "4c2a9e1f7b3d4a6e8c0f2b4d6a8e0c2f",
                "b7e3f1a9c5d24e6f8a0b2c4d6e8f0a1b"))).isEqualTo(tree(fixture("jellyfin.json")));
        assertThat(tree(MacMessages.quickConnectResult(MacQuickConnectResult.approved(3))))
                .isEqualTo(tree(fixture("jellyfin-quick-connect-result-ok.json")));
        assertThat(tree(MacMessages.quickConnectResult(MacQuickConnectResult.refused(3, "approvalUnsupported",
                "Jellyfin refused Home Control's credential for approving codes."))))
                .isEqualTo(tree(fixture("jellyfin-quick-connect-result-unsupported.json")));
    }

    @Test
    void readsACodeToApproveAndTheMacsJellyfinApp() throws IOException {
        assertThat(MacMessages.parse(fixture("jellyfin-quick-connect.json")))
                .isEqualTo(new MacInbound.QuickConnectMessage(new MacQuickConnect(3, "482913")));
        assertThat(MacMessages.parse(fixture("jellyfin-client.json"))).isEqualTo(new MacInbound.JellyfinClientMessage(
                new MacJellyfinClient("e1d2c3b4a5968778695a4b3c2d1e0f9a", "b7e3f1a9c5d24e6f8a0b2c4d6e8f0a1b")));
        assertThat(MacMessages.parse("""
                {"type":"jellyfinQuickConnect","id":4,"code":"048291"}"""))
                .isEqualTo(new MacInbound.QuickConnectMessage(new MacQuickConnect(4, "048291")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            """
            {"type":"jellyfinQuickConnect","id":3,"code":""}""",
            """
            {"type":"jellyfinQuickConnect","id":3,"code":"12345678901234567"}""",
            """
            {"type":"jellyfinQuickConnect","id":3,"code":"48a913"}""",
            """
            {"type":"jellyfinQuickConnect","id":3,"code":482913}""",
            """
            {"type":"jellyfinQuickConnect","id":"3","code":"482913"}""",
            """
            {"type":"jellyfinQuickConnect","id":3.5,"code":"482913"}""",
            """
            {"type":"jellyfinClient","deviceId":"","userId":"b7e3"}""",
            """
            {"type":"jellyfinClient","deviceId":"e1d2","userId":"not-hex-g"}""",
            """
            {"type":"jellyfinClient","deviceId":"e1d2"}"""})
    void aJellyfinMessageThatBreaksAFieldRuleIsIgnored(String frame) {
        assertThat(MacMessages.parse(frame)).isInstanceOf(MacInbound.Ignored.class);
    }

    @Test
    void anIdOfSixtyFourCharactersIsReadAndOneOfSixtyFiveIsIgnored() {
        String sixtyFour = "a".repeat(64);
        assertThat(MacMessages.parse("{\"type\":\"jellyfinClient\",\"deviceId\":\"" + sixtyFour
                + "\",\"userId\":\"B7-e3\"}"))
                .isEqualTo(new MacInbound.JellyfinClientMessage(new MacJellyfinClient(sixtyFour, "B7-e3")));
        assertThat(MacMessages.parse("{\"type\":\"jellyfinClient\",\"deviceId\":\"" + sixtyFour
                + "a\",\"userId\":\"b7e3\"}")).isInstanceOf(MacInbound.Ignored.class);
    }

    @Test
    void aCodeNeverPrints() {
        assertThat(new MacQuickConnect(3, "482913").toString()).isEqualTo("MacQuickConnect[id=3]");
        assertThat(MacMessages.parse("""
                {"type":"jellyfinQuickConnect","id":3,"code":"48a913"}""").toString()).doesNotContain("48a913");
        assertThat(MacMessages.parse("""
                {"type":"jellyfinQuickConnect","id":3,"code":"482913"}""").toString()).doesNotContain("482913");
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
                        new Welcome(1, "0.1.0", "Mac Media Center",
                                List.of("control.v1", "jellyfin.v1", "feed.v1", "requests.v1"))));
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
