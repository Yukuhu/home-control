package dev.andre.homecontrol.storage;

import org.springframework.boot.diagnostics.AbstractFailureAnalyzer;
import org.springframework.boot.diagnostics.FailureAnalysis;
import tools.jackson.core.JacksonException;
import tools.jackson.core.TokenStreamLocation;

import java.io.IOException;
import java.nio.file.FileSystemException;
import java.security.UnrecoverableKeyException;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Says in a few lines, instead of a stack trace, which stored file stops the start. The exception's message is written
 * for the household and says what to do too, so there is no action beside it.
 */
public final class StorageFailureAnalyzer extends AbstractFailureAnalyzer<StorageException> {

    @Override
    protected FailureAnalysis analyze(Throwable rootFailure, StorageException cause) {
        String message = cause.getMessage();
        String reason = reason(cause.getCause());
        String description = reason == null || message.contains(reason)
                ? message + "." : message + ". The reason: " + reason + ".";
        return new FailureAnalysis(description, null, cause);
    }

    /**
     * What the cause knows and the message does not say; the stack trace that shows it is logged at DEBUG only. A failed
     * decryption adds nothing a person can use.
     */
    private static String reason(Throwable cause) {
        return switch (cause) {
            case JacksonException damaged -> placeOf(damaged);
            case FileSystemException refused -> refused.getReason(); // its message starts with the file, named already
            // how a keystore reports a wrong password; its message can be the name of a Java class
            case IOException locked when locked.getCause() instanceof UnrecoverableKeyException ->
                    "it does not open with this password";
            case IOException failed -> failed.getMessage();
            case IllegalArgumentException unusable -> unusable.getMessage();
            case null, default -> null;
        };
    }

    /** Only the place: a parser's own message quotes what it found there, which can be a key or a token. */
    private static String placeOf(JacksonException damaged) {
        TokenStreamLocation place = damaged.getLocation();
        if (place != null && place.getLineNr() > 0) {
            return "its JSON is damaged at line " + place.getLineNr() + ", column " + place.getColumnNr();
        }
        String field = damaged.getPath().stream().map(JacksonException.Reference::getPropertyName)
                .filter(Objects::nonNull).collect(Collectors.joining("."));
        return field.isEmpty() ? null : "the value of " + field + " cannot be used";
    }
}
