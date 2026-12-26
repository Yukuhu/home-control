package dev.andre.homecontrol.storage;

import dev.andre.homecontrol.HomeControlApplication;
import dev.andre.homecontrol.adapters.androidtv.CertificateStore;
import dev.andre.homecontrol.config.Json;
import dev.andre.homecontrol.testsupport.Fixtures;
import dev.andre.homecontrol.testsupport.TestCredentials;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.diagnostics.FailureAnalysis;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import javax.crypto.AEADBadTagException;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/** What the end of the log says when a stored file does not open: people look there first. */
@ExtendWith(OutputCaptureExtension.class)
class StorageFailureAnalyzerTest {

    @TempDir
    Path data;

    /** The whole application, over the files the test put in its data directory. */
    private void failStart(String secret) {
        SpringApplicationBuilder application = new SpringApplicationBuilder(HomeControlApplication.class);

        assertThatThrownBy(() -> application.run("--server.port=0", "--home-control.data-dir=" + data,
                "--home-control.security.secret=" + secret)).hasStackTraceContaining(StorageException.class.getName());
    }

    @Test
    void aStartWithAnotherSecretEndsInWhatIsWrongInsteadOfTheCryptoError(CapturedOutput output) throws Exception {
        Files.writeString(data.resolve("secrets.json"), Fixtures.read("secrets/secrets-passphrase-v1.json"));

        failStart("not the one it was saved with");

        assertThat(output.getAll()).contains("APPLICATION FAILED TO START")
                .contains("Description:\n\n" + data.resolve("secrets.json") + " could not be decrypted: "
                        + "HOME_CONTROL_SECRET is not the value the secrets were saved with; set it to that value again.\n")
                .doesNotContain("Tag mismatch", "\tat ", "not the one it was saved with");
    }

    @Test
    void aStartWithFilesOfANewerVersionSaysSoAtTheEnd(CapturedOutput output) throws Exception {
        Files.writeString(data.resolve("devices.json"), "{\"version\": 99, \"devices\": []}");

        failStart("");

        assertThat(output.getAll()).contains("APPLICATION FAILED TO START")
                .contains("Description:\n\nthe device registry in " + data.resolve("devices.json")
                        + " was written by a newer Home Control (version 99); upgrade Home Control or restore a backup.\n")
                .doesNotContain("\tat ");
    }

    /** A key without its quotes is what the parser stumbles over, and its message quotes it. */
    @Test
    void aDamagedFileIsNamedWithThePlaceAndNotWithWhatStandsThere(CapturedOutput output) throws Exception {
        Files.writeString(data.resolve("devices.json"), """
                {"version": 3, "devices": [
                  {"id": "tv", "adapters": {"webos": {"clientKey": swordfish}}}]}
                """);

        failStart("");

        assertThat(output.getAll()).contains("Description:\n\nCould not read the device registry in "
                        + data.resolve("devices.json") + "; fix or delete it. The reason: its JSON is damaged at line 2, column ")
                .doesNotContain("swordfish", "\tat ");
    }

    private static String description(Throwable failure) {
        FailureAnalysis analysis = new StorageFailureAnalyzer().analyze(new IllegalStateException("no context", failure));

        assertThat(analysis.getCause()).isSameAs(failure);
        assertThat(analysis.getAction()).as("the description says what to do").isNull();
        return analysis.getDescription();
    }

    /** What a file with this content says when it is read as {@code type}. */
    private String unreadable(String content, Class<?> type) throws IOException {
        Path file = Files.writeString(data.resolve("notes.json"), content);
        var notes = new VersionedJsonFile<Object>(file, "the notes", 1, Object::new,
                root -> Json.MAPPER.treeToValue(root.path("note"), type), _ -> Json.MAPPER.createObjectNode());

        String description = description(catchThrowable(notes::read));

        String message = "Could not read the notes in " + file + "; fix or delete it.";
        assertThat(description).startsWith(message);
        return description.substring(message.length()).strip();
    }

    record Note(int minutes) {
    }

    @Test
    void aValueOfTheWrongKindIsNamedByItsFieldOnly() throws Exception {
        assertThat(unreadable("{\"version\": 1, \"note\": {\"minutes\": \"swordfish\"}}", Note.class))
                .isEqualTo("The reason: the value of minutes cannot be used.");
        assertThat(unreadable("{\"version\": 1, \"note\": \"swordfish\"}", int.class))
                .as("no field to name").isEmpty();
    }

    @Test
    void anEmptyFileIsCalledEmpty() throws Exception {
        assertThat(unreadable("", Note.class)).isEqualTo("The reason: it is empty or names no version.");
    }

    /** Java reports a keystore that holds nothing any more, as after the last TV was forgotten, with a class name. */
    @Test
    void aKeystoreUnderAnotherPasswordSaysSoWhateverItHolds() {
        Path file = data.resolve("keystore.p12");
        CertificateStore owner = new CertificateStore(file, "right".toCharArray());
        CertificateStore other = new CertificateStore(file, "other".toCharArray());
        String expected = "Could not read keystore " + file + "; check the keystore password and file permissions."
                + " The reason: it does not open with this password.";

        owner.save("tv", TestCredentials.clientCertificate());
        assertThat(description(catchThrowable(other::verifyReadable))).isEqualTo(expected);

        owner.delete("tv");
        assertThat(description(catchThrowable(other::verifyReadable))).isEqualTo(expected);
    }

    @Test
    void theCauseIsAddedOnlyWhereItSaysMoreThanTheMessage() {
        String message = "Could not read /data/notes.json";

        assertThat(description(new StorageException(message))).isEqualTo(message + ".");
        assertThat(description(new StorageException(message, new IOException("Input/output error"))))
                .isEqualTo(message + ". The reason: Input/output error.");
        assertThat(description(new StorageException(message, new AccessDeniedException("/data/notes.json"))))
                .isEqualTo(message + ".");
        assertThat(description(new StorageException(message, new AEADBadTagException("Tag mismatch"))))
                .isEqualTo(message + ".");
        assertThat(description(new StorageException("Invalid device tv: no such port; fix it",
                new IllegalArgumentException("no such port")))).isEqualTo("Invalid device tv: no such port; fix it.");
    }
}
