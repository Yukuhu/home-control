package dev.andre.homecontrol.core;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * A failed command or play as a log line says it: the exception's kind, the kinds of its causes, and its message on one
 * line. The message is the user-facing one, already clean where it was made (a device's words quoted without URL
 * queries or keys, a link through {@link RedactedUris}); the causes' own messages are left out, because nothing made
 * them clean.
 */
public final class FailureText {

    /** The longest text {@link #oneLine} passes on: room for a device's name and the words quoted from it. */
    public static final int MAX_CHARS = 500;

    /** How many failures of a chain are named; it also ends a chain that leads back to itself. */
    private static final int MAX_KINDS = 5;
    private static final String OWN_CODE = "dev.andre.homecontrol.";
    private static final Pattern NOT_ONE_LINE = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]");

    private FailureText() {
    }

    /**
     * For example {@code DeviceOfflineException (SocketException): Living Room TV could not be reached to press home}.
     */
    public static String of(Throwable failure) {
        String message = oneLine(failure.getMessage());
        return message.isEmpty() ? kinds(failure) : kinds(failure) + ": " + message;
    }

    /**
     * A failure nobody wrote for the user, such as a fault of this server: its kind, the kinds of its causes and the
     * place in this application it came through, for example
     * {@code NullPointerException at dev.andre.homecontrol.playback.PlaybackService.execute:171}. Its message, which
     * may quote a key, is left out.
     */
    public static String fault(Throwable failure) {
        return kinds(failure) + Arrays.stream(failure.getStackTrace())
                .filter(frame -> frame.getClassName().startsWith(OWN_CODE))
                .findFirst()
                .map(frame -> " at " + frame.getClassName() + "." + frame.getMethodName() + ":" + frame.getLineNumber())
                .orElse("");
    }

    /**
     * Control, format and line-separator characters become spaces, so no text can start a log line of its own, and a
     * text longer than {@link #MAX_CHARS} is cut with "…".
     */
    public static String oneLine(String text) {
        if (text == null) {
            return "";
        }
        String flat = NOT_ONE_LINE.matcher(text).replaceAll(" ").strip();
        if (flat.length() <= MAX_CHARS) {
            return flat;
        }
        int end = MAX_CHARS - 1;
        if (Character.isHighSurrogate(flat.charAt(end - 1))) {
            end--;
        }
        return flat.substring(0, end) + "…";
    }

    /** The failure's class and, in brackets, those of its causes, outermost first, each once. */
    private static String kinds(Throwable failure) {
        List<String> kinds = Stream.iterate(failure, Objects::nonNull, Throwable::getCause)
                .limit(MAX_KINDS)
                .map(link -> link.getClass().getSimpleName())
                .distinct()
                .toList();
        return kinds.size() == 1 ? kinds.getFirst()
                : kinds.stream().skip(1).collect(Collectors.joining(", ", kinds.getFirst() + " (", ")"));
    }
}
