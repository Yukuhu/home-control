package dev.andre.homecontrol.security;

import dev.andre.homecontrol.storage.LoginCredential;
import dev.andre.homecontrol.storage.SecretKeySource;
import dev.andre.homecontrol.storage.SecretStore;
import dev.andre.homecontrol.testsupport.FakeLoginContext;
import dev.andre.homecontrol.testsupport.LoggedLines;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class LoginServiceTest {

    static final String PASSWORD = "household password";

    @TempDir
    Path dir;

    SecretStore store;
    LoginService login;

    @BeforeEach
    void setUp() {
        SecureRandom random = new SecureRandom();
        store = new SecretStore(dir.resolve("secrets.json"),
                new SecretKeySource(null, dir.resolve("secret.key"), random), random);
        login = new LoginService(store, new Argon2PasswordHasher(random), random);
    }

    /** Real Argon2 timing cannot stage races or a full verifier; this hasher is scripted per test. */
    private LoginService withScriptedHasher(Argon2PasswordHasher hasher) {
        given(hasher.hash(anyString())).willAnswer(call -> "hash of " + call.getArgument(0));
        LoginService scripted = new LoginService(store, hasher, new SecureRandom());
        scripted.storeSecrets(Map.of("jellyfin.token", "t"), PASSWORD, PASSWORD, context(scripted, new MockHttpServletRequest()));
        return scripted;
    }

    private static LoginContext context(LoginService service, MockHttpServletRequest request) {
        return new RequestLoginContext(request, service);
    }

    private MockHttpServletRequest firstSecretStored() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        login.storeSecrets(Map.of("jellyfin.token", "t"), PASSWORD, PASSWORD, context(login, request));
        return request;
    }

    @Test
    void noLoginIsRequiredWhileThereAreNoSecrets() {
        assertThat(login.loginRequired()).isFalse();
        assertThat(login.isAuthenticated(new MockHttpServletRequest())).isTrue();
    }

    @Test
    void theFirstSecretNeedsAValidNewPassword() {
        MockHttpServletRequest request = new MockHttpServletRequest();

        var secrets = Map.of("jellyfin.token", "t");
        LoginContext requestContext = context(login, request);
        assertThatThrownBy(() -> login.storeSecrets(secrets, "short", "short", requestContext))
                .isInstanceOf(PasswordRejectedException.class)
                .hasMessage("The login password needs at least 10 characters");
        assertThatThrownBy(() -> login.storeSecrets(secrets, "long enough 1", "long enough 2", requestContext))
                .isInstanceOf(PasswordRejectedException.class)
                .hasMessage("The two passwords do not match");
        assertThat(store.hasSecrets()).isFalse();
        assertThat(request.getSession(false)).isNull();
    }

    @Test
    void storingTheFirstSecretSetsTheLoginAndLogsThisBrowserIn() {
        MockHttpServletRequest request = firstSecretStored();

        assertThat(login.loginRequired()).isTrue();
        assertThat(login.isAuthenticated(request)).isTrue();
        assertThat(login.isAuthenticated(new MockHttpServletRequest())).isFalse();
    }

    @Test
    void laterSecretsNeedAnAuthenticatedRequest() {
        MockHttpServletRequest request = firstSecretStored();

        var otherSecret = Map.of("other.token", "u");
        var anonymous = new MockHttpServletRequest();
        LoginContext anonymousContext = context(login, anonymous);
        assertThatThrownBy(() -> login.storeSecrets(otherSecret, null, null, anonymousContext))
                .isInstanceOf(LoginRequiredException.class)
                .hasMessage("Log in first");
        assertThat(store.secret("other.token")).isEmpty();

        login.storeSecrets(Map.of("other.token", "u"), null, null, context(login, request));
        assertThat(store.secret("other.token")).contains("u");
    }

    @Test
    void authenticateChecksThePasswordAndRotatesTheSessionId() {
        firstSecretStored();
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setSession(new MockHttpSession(null, "s1"));

        assertThat(login.authenticate("wrong password", context(login, request))).isFalse();
        assertThat(request.getSession().getAttribute(LoginService.SESSION_ATTRIBUTE)).isNull();
        assertThat(login.isAuthenticated(request)).isFalse();

        assertThat(login.authenticate(PASSWORD, context(login, request))).isTrue();
        assertThat(request.getSession().getId()).isNotEqualTo("s1");
        assertThat(login.isAuthenticated(request)).isTrue();
    }

    @Test
    void anOverlongPasswordIsRefusedWithoutHashing() {
        firstSecretStored();

        assertThat(login.authenticate("x".repeat(LoginService.MAX_PASSWORD_LENGTH + 1), context(login, new MockHttpServletRequest()))).isFalse();
        assertThat(login.authenticate(null, context(login, new MockHttpServletRequest()))).isFalse();
    }

    @Test
    void loggingOutEndsTheSession() {
        MockHttpServletRequest request = firstSecretStored();

        login.logout(context(login, request));

        assertThat(login.isAuthenticated(request)).isFalse();
    }

    @Test
    void changingThePasswordLogsOutOtherBrowsers() {
        firstSecretStored();
        MockHttpServletRequest a = new MockHttpServletRequest();
        MockHttpServletRequest b = new MockHttpServletRequest();
        assertThat(login.authenticate(PASSWORD, context(login, a))).isTrue();
        assertThat(login.authenticate(PASSWORD, context(login, b))).isTrue();

        LoginContext aContext = context(login, a);
        assertThatThrownBy(() -> login.changePassword("not the password", "a new password!", "a new password!", aContext))
                .isInstanceOf(WrongPasswordException.class)
                .hasMessage("The current password is wrong");
        login.changePassword(PASSWORD, "a new password!", "a new password!", context(login, a));

        assertThat(login.isAuthenticated(a)).isTrue();
        assertThat(login.isAuthenticated(b)).isFalse();
        assertThat(login.authenticate(PASSWORD, context(login, new MockHttpServletRequest()))).isFalse();
        assertThat(login.authenticate("a new password!", context(login, new MockHttpServletRequest()))).isTrue();
    }

    @Test
    void removingTheLastSecretKeepsTheLogin() {
        firstSecretStored();

        login.removeSecrets(List.of("jellyfin.token"));

        assertThat(login.loginRequired()).isTrue();
    }

    @Test
    void aPasswordIsSetWithoutAnySecretAndLogsThisBrowserIn() {
        MockHttpServletRequest request = new MockHttpServletRequest();

        login.setPassword(PASSWORD, PASSWORD, context(login, request));

        assertThat(login.loginRequired()).isTrue();
        assertThat(login.isAuthenticated(request)).isTrue();
        assertThat(login.isAuthenticated(new MockHttpServletRequest())).isFalse();
    }

    @Test
    void aSecondPasswordIsRefused() {
        login.setPassword(PASSWORD, PASSWORD, context(login, new MockHttpServletRequest()));
        var request = new MockHttpServletRequest();

        LoginContext requestContext = context(login, request);
        assertThatThrownBy(() -> login.setPassword("another password", "another password", requestContext))
                .isInstanceOf(PasswordRejectedException.class)
                .hasMessage("A login password is already set; change it instead");
    }

    /** Argon2 is slow on purpose: a request that is refused anyway does not make it run. */
    @Test
    void aSecondPasswordIsRefusedBeforeItIsHashed() {
        Argon2PasswordHasher hasher = mock(Argon2PasswordHasher.class);
        LoginService scripted = withScriptedHasher(hasher);
        clearInvocations(hasher);
        LoginContext requestContext = context(scripted, new MockHttpServletRequest());

        assertThatThrownBy(() -> scripted.setPassword("another password", "another password", requestContext))
                .isInstanceOf(PasswordRejectedException.class);
        verify(hasher, never()).hash(anyString());
    }

    /** The guesses are in the log, by address; no password is, right or wrong. */
    @Test
    void everyLoginAndPasswordChangeLeavesALineWithoutThePassword() {
        FakeLoginContext browser = FakeLoginContext.loggedOutBrowser();
        try (LoggedLines lines = LoggedLines.ofTheSecurityLog()) {
            login.setPassword(PASSWORD, PASSWORD, browser);
            login.authenticate("a wrong guess", browser);
            login.authenticate(PASSWORD, browser);
            assertThatThrownBy(() -> login.changePassword("a wrong guess", "another password", "another password", browser))
                    .isInstanceOf(WrongPasswordException.class);
            login.changePassword(PASSWORD, "another password", "another password", browser);
            assertThatThrownBy(() -> login.removePassword("a wrong guess", browser))
                    .isInstanceOf(WrongPasswordException.class);
            login.removePassword("another password", browser);

            assertThat(lines.all()).containsExactly(
                    "First login password set, from 192.168.1.20",
                    "Login failed: wrong password, from 192.168.1.20",
                    "Login succeeded, from 192.168.1.20",
                    "Login password not changed: wrong current password, from 192.168.1.20",
                    "Login password changed, from 192.168.1.20",
                    "Login password not changed: wrong current password, from 192.168.1.20",
                    "Login password removed, from 192.168.1.20");
        }
    }

    @Test
    void thePasswordSetWithTheFirstAccountIsLoggedAndLaterAccountsAreNot() {
        try (LoggedLines lines = LoggedLines.ofTheSecurityLog()) {
            MockHttpServletRequest request = firstSecretStored();
            login.storeSecrets(Map.of("tmdb.credential", "k"), null, null, context(login, request));

            assertThat(lines.all()).containsExactly("First login password set, from 127.0.0.1");
        }
    }

    @Test
    void whatChangesNothingIsNoSecurityEvent() {
        login.setPassword(PASSWORD, PASSWORD, FakeLoginContext.loggedOutBrowser());
        FakeLoginContext browser = FakeLoginContext.loggedInBrowser();
        try (LoggedLines lines = LoggedLines.ofTheSecurityLog()) {
            assertThatThrownBy(() -> login.setPassword("another password", "another password", browser))
                    .isInstanceOf(PasswordRejectedException.class);
            assertThatThrownBy(() -> login.changePassword(PASSWORD, "short", "short", browser))
                    .isInstanceOf(PasswordRejectedException.class);

            assertThat(lines.all()).isEmpty();
        }
    }

    @Test
    void theCurrentPasswordRemovesTheLogin() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        login.setPassword(PASSWORD, PASSWORD, context(login, request));
        HttpSession before = request.getSession(false);

        login.removePassword(PASSWORD, FakeLoginContext.loggedInBrowser());

        assertThat(login.loginRequired()).isFalse();
        login.setPassword("a later password", "a later password", context(login, new MockHttpServletRequest()));
        assertThat(login.isAuthenticated(before)).isFalse();
    }

    @Test
    void aWrongPasswordDoesNotRemoveTheLogin() {
        login.setPassword(PASSWORD, PASSWORD, context(login, new MockHttpServletRequest()));
        FakeLoginContext browser = FakeLoginContext.loggedInBrowser();

        assertThatThrownBy(() -> login.removePassword("not the password", browser))
                .isInstanceOf(WrongPasswordException.class);
        assertThat(login.loginRequired()).isTrue();
    }

    @Test
    void theLoginStaysWhileAnAccountIsConnectedAndTheRefusalNamesIt() {
        firstSecretStored();
        FakeLoginContext browser = FakeLoginContext.loggedInBrowser();

        assertThatThrownBy(() -> login.removePassword(PASSWORD, browser))
                .isInstanceOf(PasswordRejectedException.class)
                .isNotInstanceOf(WrongPasswordException.class)
                .hasMessage("Disconnect Jellyfin first: its credentials need the login password");
        assertThat(login.loginRequired()).isTrue();
    }

    @Test
    void aRefusalNamesEveryConnectedAccountAndAnUnknownKindByItsOwnName() {
        MockHttpServletRequest request = firstSecretStored();
        login.storeSecrets(Map.of("tmdb.api-key", "k", "custom", "x"), null, null, context(login, request));
        FakeLoginContext browser = FakeLoginContext.loggedInBrowser();

        assertThatThrownBy(() -> login.removePassword(PASSWORD, browser))
                .isInstanceOf(PasswordRejectedException.class)
                .hasMessage("Disconnect Jellyfin, TMDB and custom first: their credentials need the login password");
    }

    @Test
    void aBrowserIsNotResumedWhileNoPasswordIsSet() {
        MockHttpServletRequest request = new MockHttpServletRequest();

        assertThat(login.resume(context(login, request))).isFalse();
        assertThat(request.getSession(false)).isNull();
    }

    @Test
    void connectedAccountsAreNamedOnceEachAndDeviceSecretsAreNotAccounts() {
        store.putDeviceSecret("device.androidtv.keystore-password", "p");
        MockHttpServletRequest request = firstSecretStored();
        login.storeSecrets(Map.of("youtube.client-id", "id", "youtube.client-secret", "s", "workflow.w-0123456789ab", "x"),
                null, null, context(login, request));

        assertThat(login.connectedAccounts()).containsExactly("Jellyfin", "Workflows", "YouTube");
    }

    @Test
    void removingThePasswordIsRefusedOnceAnAccountIsConnectedMeanwhile() {
        Argon2PasswordHasher hasher = mock(Argon2PasswordHasher.class);
        given(hasher.hash(anyString())).willAnswer(call -> "hash of " + call.getArgument(0));
        LoginService scripted = new LoginService(store, hasher, new SecureRandom());
        MockHttpServletRequest request = new MockHttpServletRequest();
        scripted.setPassword(PASSWORD, PASSWORD, context(scripted, request));
        given(hasher.matches(anyString(), anyString())).willAnswer(call -> {
            store.putSecrets(Map.of("tmdb.credential", "c")); // connected while the password was being checked
            return true;
        });
        FakeLoginContext browser = FakeLoginContext.loggedInBrowser();

        assertThatThrownBy(() -> scripted.removePassword(PASSWORD, browser))
                .isInstanceOf(PasswordRejectedException.class)
                .hasMessage("Disconnect TMDB first: its credentials need the login password");
        assertThat(store.login()).isPresent();
    }

    @Test
    void aNewPasswordIsCheckedBeforeTheCurrentOneSoOnlyWrongGuessesAreWrongPasswords() {
        firstSecretStored();

        var anonymous = new MockHttpServletRequest();
        LoginContext anonymousContext = context(login, anonymous);
        assertThatThrownBy(() -> login.changePassword("not the password", "short", "short", anonymousContext))
                .isInstanceOf(PasswordRejectedException.class)
                .isNotInstanceOf(WrongPasswordException.class)
                .hasMessage("The login password needs at least 10 characters");
    }

    @Test
    void aSessionIsCheckedWithoutARequest() {
        MockHttpSession deviceOnly = new MockHttpSession();
        assertThat(login.isAuthenticated(deviceOnly)).isTrue();

        MockHttpServletRequest request = firstSecretStored();
        MockHttpSession session = (MockHttpSession) request.getSession(false);

        assertThat(login.isAuthenticated(deviceOnly)).isFalse();
        assertThat(login.isAuthenticated((MockHttpSession) null)).isFalse();
        assertThat(login.isAuthenticated(session)).isTrue();
        session.invalidate();
        assertThat(login.isAuthenticated(session)).isFalse();
    }

    @Test
    void listenersHearEveryChangeOfWhoIsLoggedIn() {
        AtomicInteger changes = new AtomicInteger();
        login.onChange(changes::incrementAndGet);

        MockHttpServletRequest request = firstSecretStored();
        assertThat(changes).hasValue(1);
        login.changePassword(PASSWORD, "a new password!", "a new password!", context(login, request));
        assertThat(changes).hasValue(2);
        login.logout(context(login, request));
        assertThat(changes).hasValue(3);
        login.removeSecrets(List.of("jellyfin.token"));
        assertThat(changes).hasValue(4);
    }

    @Test
    void withoutALoginEveryAttemptSucceedsWithoutStartingASession() {
        MockHttpServletRequest request = new MockHttpServletRequest();

        assertThat(login.authenticate("anything", context(login, request))).isTrue();
        assertThat(request.getSession(false)).isNull();
    }

    @Test
    void aNewPasswordHasAnUpperLengthLimit() {
        String longest = "x".repeat(LoginService.MAX_PASSWORD_LENGTH);
        String tooLong = longest + "x";

        assertThatThrownBy(() -> login.checkNewPassword(tooLong, tooLong))
                .isInstanceOf(PasswordRejectedException.class)
                .hasMessage("The login password can have at most 1024 characters");
        assertThatCode(() -> login.checkNewPassword(longest, longest)).doesNotThrowAnyException();
    }

    @Test
    void thereIsNoPasswordToChangeBeforeTheFirstSecret() {
        var request = new MockHttpServletRequest();

        LoginContext requestContext = context(login, request);
        assertThatThrownBy(() -> login.changePassword(PASSWORD, "a new password!", "a new password!", requestContext))
                .isInstanceOf(PasswordRejectedException.class)
                .hasMessage("There is no login password to change");
        assertThat(store.hasSecrets()).isFalse();
    }

    @Test
    void aPasswordChangedWhileTheCurrentOneWasCheckedIsNotOverwritten() {
        Argon2PasswordHasher hasher = mock(Argon2PasswordHasher.class);
        LoginService racing = withScriptedHasher(hasher);
        LoginCredential meanwhile = new LoginCredential("hash of another browser's password", "other-version");
        given(hasher.matches(PASSWORD, "hash of " + PASSWORD)).willAnswer(call -> {
            store.replaceLogin(meanwhile); // another browser finishes its own change during this check
            return true;
        });
        var request = new MockHttpServletRequest();

        LoginContext racingRequestContext = context(racing, request);
        assertThatThrownBy(() -> racing.changePassword(PASSWORD, "a new password!", "a new password!", racingRequestContext))
                .isInstanceOf(PasswordRejectedException.class)
                .isNotInstanceOf(WrongPasswordException.class)
                .hasMessage("The password was changed meanwhile; try again");
        assertThat(store.login()).contains(meanwhile);
        assertThat(request.getSession(false)).isNull();
    }

    @Test
    void atMostTwoPasswordChecksRunAtOnce() throws Exception {
        Argon2PasswordHasher hasher = mock(Argon2PasswordHasher.class);
        LoginService limited = withScriptedHasher(hasher);
        CountDownLatch checking = new CountDownLatch(2);
        CountDownLatch finish = new CountDownLatch(1);
        given(hasher.matches(eq("slow guess"), anyString())).willAnswer(call -> {
            checking.countDown();
            return !finish.await(10, SECONDS); // false: a wrong guess
        });
        given(hasher.matches(PASSWORD, "hash of " + PASSWORD)).willReturn(true);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Boolean>> slow = List.of(
                    pool.submit(() -> limited.authenticate("slow guess", context(limited, new MockHttpServletRequest()))),
                    pool.submit(() -> limited.authenticate("slow guess", context(limited, new MockHttpServletRequest()))));
            assertThat(checking.await(5, SECONDS)).isTrue();
            var third = new MockHttpServletRequest();

            LoginContext limitedThirdContext = context(limited, third);
            assertThatThrownBy(() -> limited.authenticate(PASSWORD, limitedThirdContext)).isInstanceOf(LoginBusyException.class);

            finish.countDown();
            for (Future<Boolean> guess : slow) {
                assertThat(guess.get(5, SECONDS)).isFalse();
            }
            assertThat(limited.authenticate(PASSWORD, context(limited, new MockHttpServletRequest()))).isTrue();
        } finally {
            finish.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void anInterruptedWaitForAPasswordCheckIsBusyAndKeepsTheInterrupt() {
        firstSecretStored();
        var request = new MockHttpServletRequest();
        Thread.currentThread().interrupt();
        try {
            LoginContext requestContext = context(login, request);
            assertThatThrownBy(() -> login.authenticate(PASSWORD, requestContext)).isInstanceOf(LoginBusyException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void loggingOutWithoutALiveSessionStillTellsListeners() {
        AtomicInteger changes = new AtomicInteger();
        login.onChange(changes::incrementAndGet);
        HttpSession endedElsewhere = mock(HttpSession.class);
        willThrow(new IllegalStateException("already invalidated")).given(endedElsewhere).invalidate();
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setSession(endedElsewhere);

        login.logout(context(login, new MockHttpServletRequest()));
        login.logout(context(login, request));

        assertThat(changes).hasValue(2);
    }

    @Test
    void aFailingListenerNeitherUndoesTheChangeNorSilencesTheOthers() {
        AtomicInteger changes = new AtomicInteger();
        login.onChange(() -> {
            throw new IllegalStateException("stream already closed");
        });
        login.onChange(changes::incrementAndGet);

        MockHttpServletRequest request = firstSecretStored();

        assertThat(login.isAuthenticated(request)).isTrue();
        assertThat(changes).hasValue(1);
    }

    @Test
    void secretsArePermittedToALoggedInBrowser() {
        MockHttpServletRequest request = firstSecretStored();

        assertThatCode(() -> login.permitSecrets(context(login, request), null, null)).doesNotThrowAnyException();
    }

    @Test
    void onceAPasswordIsSetSecretsNeedTheLogin() {
        firstSecretStored();
        LoginContext stranger = context(login, new MockHttpServletRequest());

        assertThatThrownBy(() -> login.permitSecrets(stranger, PASSWORD, PASSWORD))
                .isInstanceOf(LoginRequiredException.class);
    }

    @Test
    void theFirstSecretsNeedAnAcceptableNewPasswordAndNothingIsStoredYet() {
        LoginContext first = context(login, new MockHttpServletRequest());

        assertThatThrownBy(() -> login.permitSecrets(first, "short", "short")).isInstanceOf(PasswordRejectedException.class);
        assertThatCode(() -> login.permitSecrets(first, PASSWORD, PASSWORD)).doesNotThrowAnyException();
        assertThat(login.loginRequired()).isFalse();
    }

    /** Argon2 is CPU-bound for a while: on a virtual request thread it would pin one of the few carriers. */
    @Test
    void passwordsAreHashedOnTheHashingThreadsNotTheCallers() throws Exception {
        Argon2PasswordHasher hasher = mock(Argon2PasswordHasher.class);
        List<Thread> hashedOn = new CopyOnWriteArrayList<>();
        given(hasher.hash(anyString())).willAnswer(call -> {
            hashedOn.add(Thread.currentThread());
            return "hash of " + call.getArgument(0);
        });
        given(hasher.matches(anyString(), anyString())).willAnswer(call -> {
            hashedOn.add(Thread.currentThread());
            return true;
        });
        ExecutorService hashing = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("test-hash").factory());
        try (ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor()) {
            LoginService service = new LoginService(store, hasher, new SecureRandom(), hashing);
            requests.submit(() -> {
                service.storeSecrets(Map.of("jellyfin.token", "t"), PASSWORD, PASSWORD,
                        context(service, new MockHttpServletRequest()));
                return service.authenticate(PASSWORD, context(service, new MockHttpServletRequest()));
            }).get(10, SECONDS);
        } finally {
            hashing.shutdownNow();
        }

        assertThat(hashedOn).hasSizeGreaterThanOrEqualTo(2).allSatisfy(thread -> {
            assertThat(thread.isVirtual()).isFalse();
            assertThat(thread.getName()).isEqualTo("test-hash");
        });
    }
}
