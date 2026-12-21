package dev.andre.homecontrol.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

/** The start log's line of modules: each on or off, and why. */
class ModuleReportTest {

    private final MockEnvironment environment = new MockEnvironment();

    @Test
    void withNothingSetEveryModuleIsOnOrOffByDefault() {
        assertThat(ModuleReport.describe(environment)).isEqualTo("androidtv on (default), cast on (default), "
                + "webos on (default), tizen on (default), upnp on (default), sonos on (default), "
                + "bluetooth off (default), mac off (default), jellyfin on (default), youtube on (default), "
                + "tmdb on (default), pinned on (default), sports on (default), sports.thesportsdb on (default), "
                + "workflows on (default)");
    }

    @Test
    void aModuleSwitchedAwayFromItsDefaultNamesTheSettingAndItsValue() {
        environment.setProperty("home-control.jellyfin.enabled", "no");
        environment.setProperty("home-control.bluetooth.enabled", "1");

        assertThat(ModuleReport.describe(environment))
                .contains(", bluetooth on (home-control.bluetooth.enabled=1), ")
                .contains(", jellyfin off (home-control.jellyfin.enabled=no), ");
    }

    /** The packaged application.yaml sets every switch to its default, so a value that equals it says nothing more. */
    @Test
    void aSwitchSetToItsDefaultIsTheDefault() {
        environment.setProperty("home-control.androidtv.enabled", "true");
        environment.setProperty("home-control.mac.enabled", "false");

        assertThat(ModuleReport.describe(environment)).startsWith("androidtv on (default), ")
                .contains(", mac off (default), ");
    }

    @Test
    void aModuleInsideOneThatIsOffNamesItUnlessItIsOffItself() {
        environment.setProperty("home-control.sports.enabled", "false");
        assertThat(ModuleReport.describe(environment))
                .contains(", sports off (home-control.sports.enabled=false), sports.thesportsdb off (sports is off), ");

        environment.setProperty("home-control.sports.thesportsdb.enabled", "false");
        assertThat(ModuleReport.describe(environment))
                .contains(", sports.thesportsdb off (home-control.sports.thesportsdb.enabled=false), ");
    }
}
