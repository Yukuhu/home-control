package dev.andre.homecontrol.web;

import dev.andre.homecontrol.adapters.bluetooth.BluetoothScan;
import dev.andre.homecontrol.adapters.bluetooth.BluetoothSettings;
import dev.andre.homecontrol.adapters.bluetooth.bluez.BluetoothDeviceInfo;
import dev.andre.homecontrol.core.Capability;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DiscoveredDevice;
import dev.andre.homecontrol.core.content.ContentSource;
import dev.andre.homecontrol.core.content.RailDescriptor;
import dev.andre.homecontrol.core.content.SourcePreferences;
import dev.andre.homecontrol.core.playback.ContentKind;
import dev.andre.homecontrol.core.playback.ServiceLinks;
import dev.andre.homecontrol.sources.jellyfin.JellyfinSettings;
import dev.andre.homecontrol.sources.pinned.Pin;
import dev.andre.homecontrol.sources.sports.settings.SportsSettings;
import dev.andre.homecontrol.sources.sports.thesportsdb.TheSportsDbSetupController.LeagueView;
import dev.andre.homecontrol.sources.sports.thesportsdb.TheSportsDbSetupController.SearchView;
import dev.andre.homecontrol.sources.tmdb.TmdbCredential;
import dev.andre.homecontrol.sources.tmdb.TmdbSettings;
import dev.andre.homecontrol.sources.workflows.WorkflowDefinition;
import dev.andre.homecontrol.sources.workflows.WorkflowDraft;
import dev.andre.homecontrol.sources.workflows.WorkflowFixtures;
import dev.andre.homecontrol.sources.youtube.YouTubeSettings;
import dev.andre.homecontrol.testsupport.WebSliceTest;
import dev.andre.homecontrol.themes.ThemeDescriptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.util.HtmlUtils;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A screen reader can list a page's buttons by their names alone, and "Save, Save, Save" says nothing about what each
 * one saves. So no two buttons of a page share a name, however much is set up, and a name starts with the words on the
 * button, which are what voice control goes by. Shown with everything at least twice that can be there twice.
 */
class ButtonNamesTest extends WebSliceTest {

    private static final Pattern DIALOG = Pattern.compile("<dialog\\b.*?</dialog>", Pattern.DOTALL);
    /** A button, and a link that is drawn as one. */
    private static final Pattern BUTTON =
            Pattern.compile("<(button|a)\\b([^>]*+)>(.*?)</\\1>", Pattern.DOTALL);
    private static final Pattern ARIA_LABEL = Pattern.compile("\\saria-label=\"([^\"]*+)\"");

    private record Button(String name, String words) {
    }

    @Autowired
    MockMvc mockMvc;

    @BeforeEach
    void oneOfEverythingAndAnother() {
        given(login.loginRequired()).willReturn(true);
        given(login.connectedAccounts()).willReturn(List.of("Jellyfin"));

        Device livingRoom = tv("living", "Living Room", "192.168.1.50");
        Device bedroom = tv("bedroom", "Bedroom", "192.168.1.51");
        given(devices.devices()).willReturn(List.of(livingRoom, bedroom,
                speaker("AA:BB:CC:DD:EE:01"), speaker("AA:BB:CC:DD:EE:02")));
        given(devices.capabilities(anyString())).willReturn(Set.of());
        for (Device tv : List.of(livingRoom, bedroom)) {
            given(devices.capabilities(tv.id())).willReturn(
                    EnumSet.of(Capability.APP_LINK, Capability.ANDROID_APPS, Capability.CAST_RECEIVER));
            given(deviceSettings.wakesOnLan(tv.id())).willReturn(true);
        }
        given(enrollment.pairable()).willReturn(List.of(
                new DiscoveredDevice("androidtv", "SHIELD", "192.168.1.60", 6466),
                new DiscoveredDevice("androidtv", "SHIELD", "192.168.1.61", 6466),
                new DiscoveredDevice(promptPairing.adapterId(), "Kitchen", "192.168.1.62", 3001)));
        given(enrollment.addable()).willReturn(List.of(
                new DiscoveredDevice("cast", "Kitchen", "192.168.1.62", 8009),
                new DiscoveredDevice("cast", "Hallway", "192.168.1.63", 8009),
                new DiscoveredDevice("upnp", "Hallway", "192.168.1.63", 49152)));
        given(bluetoothProperties.scanDuration()).willReturn(Duration.ofSeconds(10));
        given(bluetoothPairing.lastScan()).willReturn(new BluetoothScan(Instant.now(),
                List.of(found("AA:BB:CC:DD:EE:03"), found("AA:BB:CC:DD:EE:04")), 0, null));

        jellyfinTmdbAndYouTubeAreConnected();
        given(pins.all()).willReturn(List.of(netflixPin("p-aaaaaaaaaaaa", "80057281", "Netflix link"),
                netflixPin("p-bbbbbbbbbbbb", "80100172", "Netflix link"),
                netflixPin("p-cccccccccccc", "70143836", "Breaking Bad"),
                webPin("p-dddddddddddd", "http://nas.local/play?id=1"),
                webPin("p-eeeeeeeeeeee", "http://nas.local/play?id=2")));
        given(sportsSettings.current()).willReturn(SportsSettings.empty().withKeyKind(SportsSettings.KeyKind.PERSONAL)
                .withCalendars(List.of(calendar("c-1", "German Bundesliga"), calendar("c-2", "Formula 1")))
                .withCompetitions(List.of(competition("4331", "German Bundesliga"), competition("4485", "DFB-Pokal"))));
        WorkflowDraft news = WorkflowFixtures.generated();
        given(workflowStore.all()).willReturn(List.of(workflow("w-000000000001", news),
                workflow("w-000000000002", WorkflowFixtures.singleWith(news.calls()))));
        given(workflowStore.problems()).willReturn(Map.of("w-000000000003", "invalid", "w-000000000004", "invalid"));
        twoSourcesOnTheDashboard();
    }

    private static Device tv(String id, String name, String host) {
        Map<String, Map<String, String>> adapters = new LinkedHashMap<>();
        adapters.put("androidtv", Map.of());
        adapters.put("cast", Map.of());
        return new Device(id, name, DeviceKind.ANDROID_TV, host, adapters, Instant.EPOCH);
    }

    /** Two speakers of one make in one home have the same name. */
    private static Device speaker(String address) {
        return new Device("bluetooth-" + address, "JBL Flip 5", DeviceKind.BLUETOOTH, address,
                Map.of("bluetooth", new BluetoothSettings(address, "00:1A:7D:DA:71:13", "").toMap()), Instant.EPOCH);
    }

    private static BluetoothDeviceInfo found(String address) {
        return new BluetoothDeviceInfo(address, "JBL Flip 5", "audio-card", false, false, false,
                List.of(BluetoothDeviceInfo.A2DP_SINK), null);
    }

    private void jellyfinTmdbAndYouTubeAreConnected() {
        given(jellyfinSetup.settings()).willReturn(Optional.of(new JellyfinSettings(URI.create("http://nas:8096"),
                URI.create("http://nas:8096"), "server-1", "nas", "10.11.2", "user-1", "user",
                JellyfinSettings.AuthMode.PASSWORD, "dev-1", "F007D354", Map.of())));
        given(tmdbSetup.settings()).willReturn(
                Optional.of(new TmdbSettings(TmdbCredential.Kind.BEARER, Instant.EPOCH)));
        given(youTubeSetup.hasClient()).willReturn(true);
        given(youTubeSetup.connected()).willReturn(true);
        given(youTubeSetup.settings()).willReturn(YouTubeSettings.EMPTY.withLoungeDevice("living", true));
    }

    private static Pin netflixPin(String id, String netflixTitle, String title) {
        return new Pin(id, ServiceLinks.netflixTitle(netflixTitle), ServiceLinks.NETFLIX, title, "Netflix", null,
                ContentKind.VIDEO, null, Instant.EPOCH);
    }

    /** Without a title of its own, so it is called after its host; the page keeps its query to itself. */
    private static Pin webPin(String id, String url) {
        return new Pin(id, URI.create(url), "web", "nas.local", "nas.local", null, ContentKind.VIDEO, null, Instant.EPOCH);
    }

    private static SportsSettings.CalendarEntry calendar(String id, String label) {
        return new SportsSettings.CalendarEntry(id, label, "calendar.example.org", null, Instant.EPOCH);
    }

    private static SportsSettings.CompetitionEntry competition(String id, String name) {
        return new SportsSettings.CompetitionEntry(id, name, "Soccer", "Germany", null, null, Instant.EPOCH);
    }

    private static WorkflowDefinition workflow(String id, WorkflowDraft draft) {
        return new WorkflowDefinition(WorkflowDefinition.SCHEMA_VERSION, id, 1, draft);
    }

    private void twoSourcesOnTheDashboard() {
        List<ContentSource> all = List.of(source("jellyfin", "Jellyfin"), source("youtube", "YouTube"));
        given(sources.all()).willReturn(all);
        given(railPreferences.allRailsInOrder(all)).willReturn(List.of(
                new RailDescriptor("jellyfin", "resume", "Continue watching"),
                new RailDescriptor("jellyfin", "latest", "Latest"), new RailDescriptor("youtube", "latest", "Latest")));
        given(railPreferences.defaultRefreshInterval(any())).willReturn(Duration.ofMinutes(5));
        given(sourcePreferences.current()).willReturn(SourcePreferences.defaults("de-DE", "DE"));
    }

    private ContentSource source(String id, String name) {
        ContentSource source = mock(ContentSource.class);
        given(source.id()).willReturn(id);
        given(source.displayName()).willReturn(name);
        given(sources.find(id)).willReturn(Optional.of(source));
        return source;
    }

    @Test
    void noTwoButtonsOfTheSetupPageShareAName() throws Exception {
        List<Button> buttons = buttons(get("/setup").flashAttr("sportsSearch", new SearchView("Germany", "", List.of(
                new LeagueView("4332", "German 2. Bundesliga", "Soccer", "Germany", false),
                new LeagueView("4430", "German BBL", "Basketball", "Germany", false)))));

        assertDistinctAndNamedByTheirWords(buttons);
        assertThat(buttons).extracting(Button::name).contains(
                "Pair: SHIELD (192.168.1.61)", "Add: Hallway (192.168.1.63) · Google Cast",
                "Add: Hallway (192.168.1.63) · DLNA/UPnP", "Add: German BBL",
                "Forget: Living Room at 192.168.1.50", "Split Google Cast into its own device: Bedroom at 192.168.1.51",
                "Connect: JBL Flip 5 at AA:BB:CC:DD:EE:02", "Pair and add: JBL Flip 5 at AA:BB:CC:DD:EE:03",
                "Disconnect: Jellyfin", "Reconnect: TMDB", "Test connection: YouTube", "Save player: Bedroom",
                "Switch YouTube Cast off: Living Room", "Switch YouTube Cast on: Bedroom",
                "Remove: Breaking Bad", "Remove: Netflix link · https://www.netflix.com/title/80100172",
                "Remove: nas.local · http://nas.local/play?… · number 5",
                "Remove: German Bundesliga · Calendar", "Remove: German Bundesliga · TheSportsDB",
                "Hide from dashboard: YouTube", "Save: refresh interval of Jellyfin", "Move up: Latest · YouTube");
    }

    @Test
    void noTwoButtonsOfTheAppearancePageShareAName() throws Exception {
        given(themes.themes()).willReturn(List.of(theme("default", "Default", true),
                theme("cyberpunk", "Cyberpunk", true), theme("ocean", "Ocean", false), theme("forest", "Forest", false)));

        List<Button> buttons = buttons(get("/setup/appearance"));

        assertDistinctAndNamedByTheirWords(buttons);
        assertThat(buttons).extracting(Button::name)
                .contains("Use theme: Cyberpunk", "Export: Default", "Remove: Ocean", "Remove: Forest");
    }

    private static ThemeDescriptor theme(String id, String name, boolean builtIn) {
        return new ThemeDescriptor(id, name, "1", "Home Control", "", "MIT", builtIn, "test",
                "/themes/packages/" + id + "/test/theme.css", null, "#101917", List.of());
    }

    private static void assertDistinctAndNamedByTheirWords(List<Button> buttons) {
        assertThat(buttons).extracting(Button::name).doesNotHaveDuplicates().doesNotContain("");
        assertThat(buttons).allSatisfy(button -> assertThat(button.name()).startsWith(button.words()));
    }

    /** Without those of a dialog: it is closed, and while it is open the page behind it is not there to a screen reader. */
    private List<Button> buttons(MockHttpServletRequestBuilder request) throws Exception {
        String page = mockMvc.perform(request).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return BUTTON.matcher(DIALOG.matcher(page).replaceAll("")).results()
                .filter(match -> match.group(1).equals("button") || match.group(2).contains("class=\"button\""))
                .map(match -> {
                    String words = HtmlUtils.htmlUnescape(match.group(3).replaceAll("<[^>]*+>", "")).strip();
                    Matcher label = ARIA_LABEL.matcher(match.group(2));
                    return new Button(label.find() ? HtmlUtils.htmlUnescape(label.group(1)) : words, words);
                }).toList();
    }
}
