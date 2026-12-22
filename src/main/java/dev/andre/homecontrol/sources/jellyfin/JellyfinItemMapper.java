package dev.andre.homecontrol.sources.jellyfin;

import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.ContentKind;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/** Jellyfin BaseItemDto → ContentItem. Only token-free references are attached. */
public final class JellyfinItemMapper {

    // This app's own image proxy route (same origin), not an environment-specific location to configure.
    @SuppressWarnings("java:S1075")
    public static final String IMAGE_PATH = "/sources/jellyfin/images/";
    static final String PRIMARY = "Primary";
    static final String BACKDROP = "Backdrop";
    private static final String SERIES = "Series";
    private static final String USER_DATA = "UserData";

    private JellyfinItemMapper() {
    }

    public static List<ContentItem> toItems(JsonNode array) {
        return toItems(array, JellyfinItemMapper::toItem);
    }

    /** The TV series in {@code array}, which {@link #toItems(JsonNode)} leaves out, and nothing else. */
    static List<ContentItem> toSeriesItems(JsonNode array) {
        return toItems(array, item -> isSeries(item) ? toSeries(item) : Optional.empty());
    }

    private static List<ContentItem> toItems(JsonNode array, Function<JsonNode, Optional<ContentItem>> mapper) {
        List<ContentItem> items = new ArrayList<>();
        for (JsonNode node : array) {
            mapper.apply(node).ifPresent(items::add);
        }
        return items;
    }

    /**
     * What a search may find and Play may name: a playable item or a TV series, which plays one of its episodes. Every
     * other folder (a season, an album, an artist) stays out: nothing here says what playing it would play.
     */
    static Optional<ContentItem> toItemOrSeries(JsonNode item) {
        return isSeries(item) ? toSeries(item) : toItem(item);
    }

    private static boolean isSeries(JsonNode item) {
        return SERIES.equals(item.path("Type").asString(""));
    }

    private static Optional<ContentItem> toSeries(JsonNode item) {
        String id = item.path("Id").asString("");
        if (id.isBlank()) {
            return Optional.empty();
        }
        String year = year(item);
        return Optional.of(new ContentItem(id, JellyfinSettings.SOURCE_ID, ContentKind.VIDEO,
                item.path("Name").asString(""), year == null ? "TV series" : "TV series · " + year, artwork(item),
                List.of(new JellyfinPlayable.Series(item.path("ServerId").asString(""), id)),
                progress(item, item.path(USER_DATA))));
    }

    public static Optional<ContentItem> toItem(JsonNode item) {
        String id = item.path("Id").asString("");
        if (id.isBlank() || item.path("IsFolder").asBoolean(false)) {
            return Optional.empty();
        }
        ContentKind kind = kind(item);
        String name = item.path("Name").asString("");
        String title;
        String subtitle;
        switch (kind) {
            case EPISODE -> {
                title = item.path("SeriesName").asString(name);
                subtitle = episodeLabel(item, name);
            }
            case TRACK -> {
                title = name;
                subtitle = artists(item);
            }
            default -> {
                title = name;
                subtitle = year(item);
            }
        }
        return Optional.of(new ContentItem(id, JellyfinSettings.SOURCE_ID, kind, title, subtitle, artwork(item),
                List.of(reference(item)), progress(item, item.path(USER_DATA)), null, null,
                filmBackdrop(item, kind)));
    }

    /** The reference that plays the item, from where the household stopped it. */
    static JellyfinPlayable.Item reference(JsonNode item) {
        long position = Math.max(0, item.path(USER_DATA).path("PlaybackPositionTicks").asLong(0));
        return new JellyfinPlayable.Item(item.path("ServerId").asString(""), item.path("Id").asString(""), position);
    }

    private static String year(JsonNode item) {
        int year = item.path("ProductionYear").asInt(0);
        return year > 0 ? String.valueOf(year) : null;
    }

    /** One line naming what plays: an episode with its series and number, a track with its artists. Blank for a nameless item. */
    static String playingTitle(JsonNode item) {
        ContentKind kind = kind(item);
        String name = item.path("Name").asString("").strip();
        String context = switch (kind) {
            case EPISODE -> item.path("SeriesName").asString("").strip();
            case TRACK -> artists(item);
            default -> null;
        };
        if (kind == ContentKind.EPISODE) {
            String label = episodeLabel(item, name);
            name = label == null ? "" : label;
        }
        if (context == null || context.isBlank()) {
            return name;
        }
        return name.isBlank() ? context : context + " · " + name;
    }

    private static ContentKind kind(JsonNode item) {
        return switch (item.path("Type").asString("")) {
            case "Movie" -> ContentKind.MOVIE;
            case "Episode" -> ContentKind.EPISODE;
            case "Audio" -> ContentKind.TRACK;
            default -> ContentKind.VIDEO;
        };
    }

    static String episodeLabel(JsonNode item, String name) {
        int season = item.path("ParentIndexNumber").asInt(-1);
        int episode = item.path("IndexNumber").asInt(-1);
        if (episode < 0) {
            return name.isBlank() ? null : name;
        }
        String number = season < 0 ? "E" + episode : "S" + season + ":E" + episode;
        return name.isBlank() ? number : number + " · " + name;
    }

    static String artists(JsonNode item) {
        List<String> names = new ArrayList<>();
        for (JsonNode artist : item.path("Artists")) {
            String value = artist.asString("");
            if (!value.isBlank()) {
                names.add(value);
            }
        }
        if (!names.isEmpty()) {
            return String.join(", ", names);
        }
        String albumArtist = item.path("AlbumArtist").asString("");
        return albumArtist.isBlank() ? null : albumArtist;
    }

    static Double progress(JsonNode item, JsonNode userData) {
        if (userData.path("Played").asBoolean(false)) {
            return null;
        }
        double percentage = userData.path("PlayedPercentage").asDouble(0.0);
        if (percentage > 0) {
            return Math.min(1.0, percentage / 100.0);
        }
        long position = userData.path("PlaybackPositionTicks").asLong(0);
        long runtime = item.path("RunTimeTicks").asLong(0);
        return position > 0 && runtime > 0 ? Math.min(1.0, (double) position / runtime) : null;
    }

    static URI artwork(JsonNode item) {
        String own = item.path("ImageTags").path(PRIMARY).asString("");
        if (!own.isBlank()) {
            return image(item.path("Id").asString(""), PRIMARY, own);
        }
        String seriesId = item.path("SeriesId").asString("");
        String seriesTag = item.path("SeriesPrimaryImageTag").asString("");
        if (!seriesId.isBlank() && !seriesTag.isBlank()) {
            return image(seriesId, PRIMARY, seriesTag);
        }
        String albumId = item.path("AlbumId").asString("");
        String albumTag = item.path("AlbumPrimaryImageTag").asString("");
        if (!albumId.isBlank() && !albumTag.isBlank()) {
            return image(albumId, PRIMARY, albumTag);
        }
        return null;
    }

    /**
     * A film's own backdrop, by the tag Jellyfin lists for it; null when it lists none, so that no device is sent to a
     * picture that is not there. Episodes and music have none of their own.
     */
    static URI filmBackdrop(JsonNode item, ContentKind kind) {
        String tag = item.path("BackdropImageTags").path(0).asString("");
        return kind != ContentKind.MOVIE || tag.isBlank() ? null : image(item.path("Id").asString(""), BACKDROP, tag);
    }

    /**
     * The proxied picture of {@code itemId}, or null when the server sent something that is no Jellyfin id: such an
     * id would break the address (failing the whole rail) or point the browser at another path of this app.
     */
    private static URI image(String itemId, String type, String tag) {
        try {
            JellyfinClient.id(itemId);
        } catch (IllegalArgumentException _) {
            return null;
        }
        return URI.create(IMAGE_PATH + itemId + "/" + type + "?tag=" + URLEncoder.encode(tag, StandardCharsets.UTF_8));
    }
}
