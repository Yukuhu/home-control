package dev.andre.homecontrol.sources.jellyfin;

import dev.andre.homecontrol.content.RailCache;
import dev.andre.homecontrol.core.DeviceForgottenEvent;
import dev.andre.homecontrol.storage.StorageException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.DefaultApplicationArguments;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class JellyfinConfigurationTest {

    /** A connect or disconnect has the rail cache drop the cached rails and list and load the ones offered now. */
    @Test
    void aChangeHasTheRailCacheLoadTheRailsOfferedNow() throws Exception {
        JellyfinSetupService setup = mock(JellyfinSetupService.class);
        RailCache rails = mock(RailCache.class);
        new JellyfinConfiguration().jellyfinChangeHook(setup, rails).run(new DefaultApplicationArguments());
        ArgumentCaptor<Runnable> listener = ArgumentCaptor.forClass(Runnable.class);
        verify(setup).onChanged(listener.capture());

        listener.getValue().run();

        verify(rails).accountChanged(JellyfinSettings.SOURCE_ID);
    }

    @Test
    void aForgottenDeviceIsLetGoAndASettingsFileThatCannotBeWrittenFailsNothingElse() {
        JellyfinSetupService setup = mock(JellyfinSetupService.class);
        doThrow(new StorageException("sources.json is read-only")).when(setup).forgetDevice("mac-a");
        JellyfinConfiguration.ForgottenDevices forgotten = new JellyfinConfiguration().jellyfinForgottenDevices(setup);

        assertThatCode(() -> forgotten.forgotten(new DeviceForgottenEvent("mac-a"))).doesNotThrowAnyException();

        verify(setup).forgetDevice("mac-a");
    }
}
