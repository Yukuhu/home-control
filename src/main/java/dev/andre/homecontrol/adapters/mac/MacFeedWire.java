package dev.andre.homecontrol.adapters.mac;

import dev.andre.homecontrol.adapters.mac.protocol.MacFeedRail;
import dev.andre.homecontrol.adapters.mac.protocol.MacFeedTile;
import dev.andre.homecontrol.core.content.FeedRail;
import dev.andre.homecontrol.core.content.FeedTile;
import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.ContentKind;
import dev.andre.homecontrol.core.playback.DevicePlayback.Playable;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Home Control's rows as protocol v1's {@code feed.v1} records (the Mac Media Center repository's
 * {@code docs/protocol/v1}): a row's key is {@code <source>.<rail>} made safe, a tile keeps its source's ids, and
 * whatever breaks the protocol's rules is cut or left out. Pure.
 */
final class MacFeedWire {

    static final int MAX_RAILS = 20;
    static final int MAX_TILES = 50;
    private static final Pattern SOURCE = Pattern.compile("[a-z0-9.-]{1,32}");
    private static final Pattern UNSAFE_IN_KEY = Pattern.compile("[^A-Za-z0-9._-]");
    private static final int MAX_KEY = 64;
    private static final int MAX_ITEM = 256;
    private static final int MAX_RAIL_TITLE = 100;
    private static final int MAX_TEXT = 200;
    private static final int MAX_SERVICE = 64;
    private static final int MAX_URL = 2_048;

    private MacFeedWire() {
    }

    /** A row's key on the wire. */
    static String key(String sourceId, String railId) {
        String key = UNSAFE_IN_KEY.matcher(sourceId + "." + railId).replaceAll("-");
        return cut(key, MAX_KEY);
    }

    /** The first rows, each key once; a row whose key comes again is left out. */
    static List<MacFeedRail> rails(List<FeedRail> rails, Function<ContentItem, Playable> playable) {
        List<MacFeedRail> wire = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        for (FeedRail rail : rails) {
            if (wire.size() == MAX_RAILS) {
                break;
            }
            MacFeedRail mapped = rail(rail, playable);
            if (keys.add(mapped.key())) {
                wire.add(mapped);
            }
        }
        return List.copyOf(wire);
    }

    static MacFeedRail rail(FeedRail rail, Function<ContentItem, Playable> playable) {
        List<MacFeedTile> tiles = new ArrayList<>();
        for (FeedTile tile : rail.tiles()) {
            if (tiles.size() == MAX_TILES) {
                break;
            }
            MacFeedTile mapped = tile(tile, playable.apply(tile.item()));
            if (mapped != null) {
                tiles.add(mapped);
            }
        }
        String status = rail.status().name().toLowerCase(Locale.ROOT);
        String source = SOURCE.matcher(rail.sourceId()).matches() ? rail.sourceId() : null;
        String title = rail.title() == null || rail.title().isBlank() ? rail.railId() : rail.title();
        return new MacFeedRail(key(rail.sourceId(), rail.railId()), cut(title, MAX_RAIL_TITLE), status,
                rail.error() == null ? null : cut(rail.error(), MAX_TEXT), source, tiles);
    }

    /** Null for a tile whose ids the protocol refuses: the Mac could never name it in a request. */
    static MacFeedTile tile(FeedTile tile, Playable playable) {
        ContentItem item = tile.item();
        if (!SOURCE.matcher(item.sourceId()).matches() || item.id().isEmpty()
                || item.id().codePointCount(0, item.id().length()) > MAX_ITEM
                || item.title() == null || item.title().isBlank()) {
            return null;
        }
        return new MacFeedTile(item.sourceId(), item.id(), kind(item.kind()), cut(item.title(), MAX_TEXT),
                blankToNull(item.subtitle(), MAX_TEXT), url(tile.artwork()), url(tile.backdrop()), item.progress(),
                item.startsAt(), item.endsAt(), blankToNull(tile.service(), MAX_SERVICE), playableHere(playable),
                playable == Playable.START_PAGE ? "startPage" : null);
    }

    static String playableHere(Playable playable) {
        return switch (playable) {
            case YES, START_PAGE -> "yes";
            case MAYBE -> "maybe";
            case NO -> "no";
        };
    }

    private static String kind(ContentKind kind) {
        return switch (kind) {
            case MOVIE -> "movie";
            case EPISODE -> "episode";
            case VIDEO -> "video";
            case LIVE_EVENT -> "live";
            case APP -> "app";
            case TRACK -> "other";
        };
    }

    /** Only an absolute {@code http} or {@code https} address of a host, without user info: the device fetches it. */
    private static String url(URI uri) {
        if (uri == null || uri.getHost() == null || uri.getRawUserInfo() != null
                || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))) {
            return null;
        }
        String text = uri.toString();
        return text.length() <= MAX_URL ? text : null;
    }

    private static String blankToNull(String text, int max) {
        return text == null || text.isBlank() ? null : cut(text, max);
    }

    /** The first {@code max} code points. */
    static String cut(String text, int max) {
        return text.codePointCount(0, text.length()) <= max
                ? text : text.substring(0, text.offsetByCodePoints(0, max));
    }
}
