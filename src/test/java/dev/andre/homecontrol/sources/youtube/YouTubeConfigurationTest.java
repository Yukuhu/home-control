package dev.andre.homecontrol.sources.youtube;

import dev.andre.homecontrol.content.RailCache;
import dev.andre.homecontrol.core.DeviceForgottenEvent;
import dev.andre.homecontrol.core.content.ContentSourceException;
import dev.andre.homecontrol.storage.StorageException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.boot.DefaultApplicationArguments;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

class YouTubeConfigurationTest {

    /**
     * A grant clears the feeds before the rail cache lists and loads the new account's rails, so no load reads the old
     * account's; and the rails are listed before the channel is looked up, so a lookup that fails leaves them listed.
     */
    @Test
    void aGrantHasTheNewAccountsRailsLoadedBeforeTheChannelIsLookedUp() throws Exception {
        YouTubeAuthorizationService authorization = mock(YouTubeAuthorizationService.class);
        YouTubeAccount account = mock(YouTubeAccount.class);
        YouTubeContentSource source = mock(YouTubeContentSource.class);
        RailCache rails = mock(RailCache.class);
        given(account.refreshChannel()).willThrow(
                new YouTubeException(ContentSourceException.Kind.UNREACHABLE, "Could not reach YouTube"));
        new YouTubeConfiguration().youTubeConnectHook(authorization, account, source, rails)
                .run(new DefaultApplicationArguments());
        ArgumentCaptor<Runnable> hook = ArgumentCaptor.forClass(Runnable.class);
        verify(authorization).onConnected(hook.capture());

        assertThatThrownBy(hook.getValue()::run).isInstanceOf(YouTubeException.class);

        InOrder order = inOrder(source, rails, account);
        order.verify(source).forgetAccount();
        order.verify(rails).accountChanged(YouTubeSettings.SOURCE_ID);
        order.verify(account).refreshChannel();
    }

    /** The rails that the same channel's choices bring back are listed and loaded at once, the others left alone. */
    @Test
    void aRestoreOfTheSameChannelsChoicesHasTheRailCacheListTheRailsTheyAdd() throws Exception {
        YouTubeAuthorizationService authorization = mock(YouTubeAuthorizationService.class);
        RailCache rails = mock(RailCache.class);
        new YouTubeConfiguration().youTubeConnectHook(authorization, mock(YouTubeAccount.class),
                mock(YouTubeContentSource.class), rails).run(new DefaultApplicationArguments());
        ArgumentCaptor<Runnable> hook = ArgumentCaptor.forClass(Runnable.class);
        verify(authorization).onChoicesRestored(hook.capture());

        hook.getValue().run();

        verify(rails).offeringChanged(YouTubeSettings.SOURCE_ID);
        verifyNoMoreInteractions(rails);
    }

    @Test
    void aDisconnectHasTheRailCacheDropTheAccountsRails() throws Exception {
        YouTubeSetupService setup = mock(YouTubeSetupService.class);
        RailCache rails = mock(RailCache.class);
        new YouTubeConfiguration().youTubeDisconnectHook(setup, rails).run(new DefaultApplicationArguments());
        ArgumentCaptor<Runnable> hook = ArgumentCaptor.forClass(Runnable.class);
        verify(setup).onDisconnected(hook.capture());

        hook.getValue().run();

        verify(rails).accountChanged(YouTubeSettings.SOURCE_ID);
    }

    @Test
    void aForgottenDeviceIsLetGoAndASettingsFileThatCannotBeWrittenFailsNothingElse() {
        YouTubeSetupService setup = mock(YouTubeSetupService.class);
        doThrow(new StorageException("sources.json is read-only")).when(setup).forgetDevice("cast-10-0-0-9");
        YouTubeConfiguration.ForgottenDevices forgotten = new YouTubeConfiguration().youTubeForgottenDevices(setup);

        assertThatCode(() -> forgotten.forgotten(new DeviceForgottenEvent("cast-10-0-0-9")))
                .doesNotThrowAnyException();

        verify(setup).forgetDevice("cast-10-0-0-9");
    }
}
