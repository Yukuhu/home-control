package dev.andre.homecontrol.sources.jellyfin;

import dev.andre.homecontrol.core.content.ContentSource;
import dev.andre.homecontrol.core.content.ContentSourceException;
import dev.andre.homecontrol.core.content.Rail;
import dev.andre.homecontrol.core.content.RailDescriptor;
import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.ContentKind;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Continue watching, next up and latest-in-library rails, read straight from Jellyfin every time. */
public class JellyfinContentSource implements ContentSource {

    private static final String ITEMS = "Items";
    private static final String FALSE = "false";
    private static final String INCLUDE_ITEM_TYPES = "includeItemTypes";
    private static final String USER_ID = "userId";

    static final RailDescriptor RESUME = new RailDescriptor(JellyfinSettings.SOURCE_ID, "resume", "Continue watching");
    static final RailDescriptor NEXT_UP = new RailDescriptor(JellyfinSettings.SOURCE_ID, "next-up", "Next up");
    static final RailDescriptor LATEST = new RailDescriptor(JellyfinSettings.SOURCE_ID, "latest", "Latest in library");
    static final RailDescriptor MUSIC_RECENT = new RailDescriptor(JellyfinSettings.SOURCE_ID, "music-recent", "Recently played music");
    static final RailDescriptor MUSIC_LATEST = new RailDescriptor(JellyfinSettings.SOURCE_ID, "music-latest", "Latest music");
    private static final String IMAGE_TYPES = "Primary,Thumb,Backdrop";

    private final JellyfinClient client;
    private final JellyfinSetupService setup;
    private final JellyfinProperties properties;
    private final Clock clock;

    public JellyfinContentSource(JellyfinClient client, JellyfinSetupService setup, JellyfinProperties properties, Clock clock) {
        this.client = client;
        this.setup = setup;
        this.properties = properties;
        this.clock = clock;
    }

    @Override
    public String id() {
        return JellyfinSettings.SOURCE_ID;
    }

    @Override
    public String displayName() {
        return "Jellyfin";
    }

    @Override
    public boolean available() {
        return setup.connection().isPresent();
    }

    /**
     * The item's artwork from the device-facing server address, where a device fetches it anonymously as the Cast and
     * stream paths do (ADR 0010), in place of this application's proxied path.
     */
    @Override
    public Optional<URI> deviceArtwork(ContentItem item) {
        URI artwork = item.artwork();
        if (artwork == null || artwork.isAbsolute() || artwork.getRawPath() == null
                || !artwork.getRawPath().startsWith(JellyfinItemMapper.IMAGE_PATH)) {
            return Optional.empty();
        }
        // "<id>/Primary": the proxy's own shape, made from a checked Jellyfin id.
        String[] parts = artwork.getRawPath().substring(JellyfinItemMapper.IMAGE_PATH.length()).split("/", -1);
        if (parts.length != 2 || !"Primary".equals(parts[1])) {
            return Optional.empty();
        }
        String query = artwork.getRawQuery() == null ? "" : "?" + artwork.getRawQuery();
        return deviceImage(parts[0] + "/Images/Primary" + query);
    }

    /** A film's backdrop, from the same address; episodes and music have none of their own. */
    @Override
    public Optional<URI> deviceBackdrop(ContentItem item) {
        if (item.kind() != ContentKind.MOVIE) {
            return Optional.empty();
        }
        try {
            JellyfinClient.id(item.id());
        } catch (IllegalArgumentException _) {
            return Optional.empty();
        }
        return deviceImage(item.id() + "/Images/Backdrop");
    }

    private Optional<URI> deviceImage(String path) {
        return setup.settings().map(JellyfinSettings::deviceServerUrl)
                .map(base -> URI.create(withoutTrailingSlashes(base.toString()) + "/Items/" + path));
    }

    private static String withoutTrailingSlashes(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(0, end);
    }

    @Override
    public List<RailDescriptor> rails() {
        return available() ? List.of(RESUME, NEXT_UP, LATEST, MUSIC_RECENT, MUSIC_LATEST) : List.of();
    }

    @Override
    public Rail rail(String railId) {
        JellyfinConnection connection = connection();
        return switch (railId) {
            case "resume" -> new Rail(RESUME, JellyfinItemMapper.toItems(client.get(connection, "/UserItems/Resume",
                    listQuery(connection, "mediaTypes", "Video")).path(ITEMS)), clock.instant());
            case "next-up" -> new Rail(NEXT_UP, JellyfinItemMapper.toItems(client.get(connection, "/Shows/NextUp",
                    listQuery(connection, "enableResumable", FALSE)).path(ITEMS)), clock.instant());
            case "latest" -> new Rail(LATEST, JellyfinItemMapper.toItems(client.get(connection, "/Items/Latest",
                    listQuery(connection, INCLUDE_ITEM_TYPES, "Movie,Episode", "groupItems", FALSE))), clock.instant());
            case "music-recent" -> new Rail(MUSIC_RECENT, JellyfinItemMapper.toItems(client.get(connection, "/Items",
                    listQuery(connection, INCLUDE_ITEM_TYPES, "Audio", "recursive", "true", "filters", "IsPlayed",
                            "sortBy", "DatePlayed", "sortOrder", "Descending")).path(ITEMS)), clock.instant());
            case "music-latest" -> new Rail(MUSIC_LATEST, JellyfinItemMapper.toItems(client.get(connection, "/Items/Latest",
                    listQuery(connection, INCLUDE_ITEM_TYPES, "Audio", "groupItems", FALSE))), clock.instant());
            default -> throw new IllegalArgumentException("Jellyfin has no rail '" + railId + "'");
        };
    }

    @Override
    public Optional<ContentItem> item(String itemId) {
        JellyfinConnection connection = connection();
        String id;
        try {
            id = JellyfinClient.id(itemId);
        } catch (IllegalArgumentException _) {
            return Optional.empty();
        }
        try {
            return JellyfinItemMapper.toItem(client.get(connection, "/Items/" + id, Map.of(USER_ID, connection.userId())));
        } catch (JellyfinException e) {
            if (e.kind() == ContentSourceException.Kind.NOT_FOUND) {
                return Optional.empty();
            }
            throw e;
        }
    }

    @Override
    public boolean searchable() {
        return true;
    }

    @Override
    public List<ContentItem> search(String query, int limit) {
        JellyfinConnection connection = connection();
        Map<String, String> params = new LinkedHashMap<>();
        params.put(USER_ID, connection.userId());
        params.put("searchTerm", query);
        params.put("recursive", "true");
        params.put(INCLUDE_ITEM_TYPES, "Movie,Episode,Video,MusicVideo,Audio");
        params.put("limit", String.valueOf(limit));
        params.put("enableUserData", "true");
        params.put("enableImageTypes", IMAGE_TYPES);
        params.put("imageTypeLimit", "1");
        return JellyfinItemMapper.toItems(client.get(connection, "/Items", params).path(ITEMS));
    }

    /** Continue watching changes while the household watches. */
    @Override
    public Duration defaultRefreshInterval() {
        return Duration.ofMinutes(5);
    }

    JellyfinConnection connection() {
        return setup.connection().orElseThrow(JellyfinException::notConnected);
    }

    Map<String, String> listQuery(JellyfinConnection connection, String... extra) {
        Map<String, String> query = new LinkedHashMap<>();
        query.put(USER_ID, connection.userId());
        query.put("limit", String.valueOf(properties.railSize()));
        for (int i = 0; i + 1 < extra.length; i += 2) {
            query.put(extra[i], extra[i + 1]);
        }
        query.put("enableUserData", "true");
        query.put("enableImageTypes", IMAGE_TYPES);
        query.put("imageTypeLimit", "1");
        return query;
    }
}
