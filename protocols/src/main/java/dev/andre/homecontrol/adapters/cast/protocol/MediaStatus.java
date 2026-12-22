package dev.andre.homecontrol.adapters.cast.protocol;

import tools.jackson.databind.JsonNode;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** One entry of a MEDIA_STATUS {@code status} array. Nullable fields were absent. */
public record MediaStatus(long mediaSessionId, String playerState, double currentTime, String contentId,
                          String title, Double duration, String idleReason, Long supportedMediaCommands) {

    /** The bit of {@code supportedMediaCommands} that says the media can be paused. */
    private static final long PAUSE = 1;

    public static List<MediaStatus> parse(JsonNode statusArray) {
        List<MediaStatus> statuses = new ArrayList<>();
        for (JsonNode entry : statusArray) {
            JsonNode media = entry.path("media");
            JsonNode metadata = media.path("metadata");
            statuses.add(new MediaStatus(
                    entry.path("mediaSessionId").asLong(0),
                    entry.path("playerState").asString("IDLE"),
                    entry.path("currentTime").asDouble(0.0),
                    media.has("contentId") ? media.path("contentId").asString("") : null,
                    metadata.has("title") ? metadata.path("title").asString("") : null,
                    media.path("duration").isNumber() ? media.path("duration").asDouble(0.0) : null,
                    entry.has("idleReason") ? entry.path("idleReason").asString("") : null,
                    entry.path("supportedMediaCommands").isNumber()
                            ? entry.path("supportedMediaCommands").asLong(0) : null));
        }
        return List.copyOf(statuses);
    }

    /** Receivers send {@code media} once per session; later statuses inherit it. */
    public MediaStatus fillFrom(MediaStatus previous) {
        if (previous == null || previous.mediaSessionId != mediaSessionId) {
            return this;
        }
        return new MediaStatus(mediaSessionId, playerState, currentTime,
                contentId != null ? contentId : previous.contentId,
                title != null ? title : previous.title,
                duration != null ? duration : previous.duration,
                idleReason,
                supportedMediaCommands != null ? supportedMediaCommands : previous.supportedMediaCommands);
    }

    /** False only when the receiver says that this media cannot be paused, as for a live stream. */
    public boolean canPause() {
        return supportedMediaCommands == null || (supportedMediaCommands & PAUSE) != 0;
    }

    /** Cast's player states, as this server tells them apart. */
    public enum PlayerState { PLAYING, PAUSED, IDLE, BUFFERING }

    /** LOADING and anything a newer receiver invents count as buffering. */
    public PlayerState state() {
        return switch (playerState) {
            case "PLAYING" -> PlayerState.PLAYING;
            case "PAUSED" -> PlayerState.PAUSED;
            case "IDLE" -> PlayerState.IDLE;
            case null, default -> PlayerState.BUFFERING;
        };
    }

    /** The title, else the URL's file name, else a placeholder. */
    public String displayTitle() {
        if (title != null && !title.isBlank()) {
            return title;
        }
        if (contentId != null && !contentId.isBlank()) {
            String path = contentId.split("[?#]", 2)[0];
            String name = path.substring(path.lastIndexOf('/') + 1);
            if (!name.isBlank()) {
                return decoded(name);
            }
        }
        return "Unknown media";
    }

    /** A file name as a person reads it; one that is not validly escaped (a bare %) as it came. */
    private static String decoded(String name) {
        try {
            // A path "+" is a literal plus; URLDecoder would read it as a form-encoded space.
            return URLDecoder.decode(name.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException _) {
            return name;
        }
    }
}
