package dev.andre.homecontrol.sources.jellyfin;

import dev.andre.homecontrol.core.DeviceForgottenEvent;
import dev.andre.homecontrol.storage.StorageException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class JellyfinConfigurationTest {

    @Test
    void aForgottenDeviceIsLetGoAndASettingsFileThatCannotBeWrittenFailsNothingElse() {
        JellyfinSetupService setup = mock(JellyfinSetupService.class);
        doThrow(new StorageException("sources.json is read-only")).when(setup).forgetDevice("mac-a");
        JellyfinConfiguration.ForgottenDevices forgotten = new JellyfinConfiguration().jellyfinForgottenDevices(setup);

        assertThatCode(() -> forgotten.forgotten(new DeviceForgottenEvent("mac-a"))).doesNotThrowAnyException();

        verify(setup).forgetDevice("mac-a");
    }
}
