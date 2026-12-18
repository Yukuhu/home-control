package dev.andre.homecontrol.adapters.net;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Words a device sends that Home Control passes on, in a refusal's message and from there into logs and the browser.
 * A device may echo the stream URL it was given, and a stream URL can carry credentials (a Jellyfin {@code ApiKey}),
 * so URL queries, user info and API key or token values are cut out first.
 */
public final class DeviceText {

    /** The longest device text {@link #quote} passes on. */
    public static final int MAX_CHARS = 200;

    /**
     * A URL of any scheme, Sonos's {@code x-rincon-mp3radio} too, with its query. A scheme starts where a run of scheme
     * characters starts, so a long word is read once, not once per letter.
     */
    private static final Pattern URL_QUERY = Pattern.compile(
            "(?<![a-z0-9+.-])([a-z0-9+.-]+://[^\\s?#'\"]*+)\\?[^\\s'\"]*", Pattern.CASE_INSENSITIVE);
    private static final Pattern URL_USERINFO = Pattern.compile("//[^\\s/@'\"]+@");
    /** Also percent-encoded, and right after a letter: an encoded URL puts {@code %26} before {@code ApiKey%3D}. */
    private static final Pattern LOOSE_KEY =
            Pattern.compile("(api_?key|token)(=|%3D)[^\\s&'\"]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern NOT_ONE_LINE = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]");

    private DeviceText() {
    }

    /**
     * The device's words as a message may quote them: {@link #redact redacted}, on one line (control, format and
     * line-separator characters become spaces), and cut to {@link #MAX_CHARS} with "…". Null is empty.
     */
    public static String quote(String text) {
        if (text == null) {
            return "";
        }
        String flat = NOT_ONE_LINE.matcher(redact(text)).replaceAll(" ").strip();
        if (flat.length() <= MAX_CHARS) {
            return flat;
        }
        int end = MAX_CHARS - 1;
        if (Character.isHighSurrogate(flat.charAt(end - 1))) {
            end--;
        }
        return flat.substring(0, end) + "…";
    }

    /**
     * Without the queries of URLs of any scheme, user info, and {@code api_key}, {@code apikey} or {@code token}
     * values, percent-encoded or not; null stays null.
     */
    public static String redact(String text) {
        if (text == null) {
            return null;
        }
        String withoutQueries = URL_QUERY.matcher(text)
                .replaceAll(match -> Matcher.quoteReplacement(match.group(1)) + "?…");
        String withoutUserinfo = URL_USERINFO.matcher(withoutQueries).replaceAll("//…@");
        return LOOSE_KEY.matcher(withoutUserinfo)
                .replaceAll(match -> Matcher.quoteReplacement(match.group(1) + match.group(2)) + "…");
    }
}
