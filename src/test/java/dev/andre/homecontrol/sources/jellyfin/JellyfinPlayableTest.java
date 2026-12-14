package dev.andre.homecontrol.sources.jellyfin;

import dev.andre.homecontrol.core.Capability;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.Set;

import static dev.andre.homecontrol.testsupport.Planners.unroutableReason;
import static org.assertj.core.api.Assertions.assertThat;

/** What a person reads when nothing routes a Jellyfin reference, even with every capability. */
class JellyfinPlayableTest {

    @Test
    void everyJellyfinReferenceNamesWhatIsMissing() {
        Set<Capability> all = EnumSet.allOf(Capability.class);

        assertThat(unroutableReason(new JellyfinPlayable.Item("srv", "item-1", 0), all))
                .isEqualTo("Jellyfin is switched off on this server");
        assertThat(unroutableReason(new JellyfinPlayable.Session("s", "item-1", 0, "Android TV"), all))
                .isEqualTo("the open Jellyfin app cannot be controlled");
        assertThat(unroutableReason(new JellyfinPlayable.Vlc("item-1"), all)).isEqualTo("VLC cannot be opened on this device");
        assertThat(unroutableReason(new JellyfinPlayable.App("item-1", 0), all))
                .isEqualTo("the Jellyfin app cannot be started on this device");
    }

    @Test
    void everyJellyfinReferenceNamesItsKind() {
        assertThat(new JellyfinPlayable.Item("srv", "item-1", 0).kindLabel()).isEqualTo("Jellyfin");
        assertThat(new JellyfinPlayable.Session("s", "item-1", 0, "Android TV").kindLabel()).isEqualTo("Jellyfin app");
        assertThat(new JellyfinPlayable.Vlc("item-1").kindLabel())
                .isEqualTo("Open in VLC (from beginning; no Jellyfin progress tracking)");
    }

    @Test
    void fromTheStartIsTheSameItemWithoutItsResumePoint() {
        assertThat(new JellyfinPlayable.Item("srv", "item-1", 600).fromStart())
                .isEqualTo(new JellyfinPlayable.Item("srv", "item-1", 0));
        JellyfinPlayable.Item fresh = new JellyfinPlayable.Item("srv", "item-1", 0);
        assertThat(fresh.fromStart()).isSameAs(fresh);
    }

    @Test
    void aWebReferenceNamesItsKindAndWhatIsMissing() {
        assertThat(new JellyfinPlayable.Web("item-1", 0).kindLabel()).isEqualTo("Jellyfin");
        assertThat(unroutableReason(new JellyfinPlayable.Web("item-1", 0), EnumSet.allOf(Capability.class)))
                .isEqualTo("Jellyfin cannot be opened on this device");
    }
}
