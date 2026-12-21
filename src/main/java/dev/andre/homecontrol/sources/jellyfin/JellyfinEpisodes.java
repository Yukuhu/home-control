package dev.andre.homecontrol.sources.jellyfin;

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Which episode a TV series plays: the one Jellyfin lists as next up for the household's user. That may be a special,
 * from season 0, which Jellyfin puts in its place among the seasons when it knows when it airs. Jellyfin lists none once
 * everything after the last watched episode is watched too; then it is the first unwatched episode, or, with all of them
 * watched, the first, and a special only when there is nothing else.
 */
final class JellyfinEpisodes {

    /** How many episodes one question asks for. */
    private static final int PAGE = 100;
    private static final int SPECIALS = 0;

    private final JellyfinClient client;

    JellyfinEpisodes(JellyfinClient client) {
        this.client = client;
    }

    /** Empty for a series without an episode in the library. */
    Optional<JsonNode> next(JellyfinConnection connection, String seriesId) {
        String series = JellyfinClient.id(seriesId);
        return nextUp(connection, series)
                .or(() -> first(connection, series, Map.of("filters", "IsUnplayed")))
                .or(() -> first(connection, series, Map.of()));
    }

    private Optional<JsonNode> nextUp(JellyfinConnection connection, String series) {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("userId", connection.userId());
        query.put("seriesId", series);
        query.put("limit", "1");
        // Unlike the Next up rail, which leaves a begun episode to Continue watching.
        query.put("enableResumable", "true");
        query.put("enableUserData", "true");
        return episodes(client.get(connection, "/Shows/NextUp", query)).stream().findFirst();
    }

    /** Jellyfin sorts the specials first, so this asks on while an answer holds nothing else. */
    private Optional<JsonNode> first(JellyfinConnection connection, String series, Map<String, String> filters) {
        Optional<JsonNode> special = Optional.empty();
        int start = 0;
        int total;
        do {
            JsonNode answer = list(connection, series, filters, start);
            List<JsonNode> episodes = episodes(answer);
            Optional<JsonNode> regular = episodes.stream()
                    .filter(episode -> episode.path("ParentIndexNumber").asInt(-1) != SPECIALS).findFirst();
            if (regular.isPresent()) {
                return regular;
            }
            special = special.or(() -> episodes.stream().findFirst());
            total = answer.path("TotalRecordCount").asInt(0);
            start += PAGE;
        } while (start < total);
        return special;
    }

    private JsonNode list(JellyfinConnection connection, String series, Map<String, String> filters, int start) {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("userId", connection.userId());
        query.put("parentId", series);
        query.put("recursive", "true");
        query.put("includeItemTypes", "Episode");
        // Episodes Jellyfin knows of but has no file for.
        query.put("excludeLocationTypes", "Virtual");
        query.putAll(filters);
        query.put("sortBy", "ParentIndexNumber,IndexNumber");
        query.put("sortOrder", "Ascending");
        query.put("startIndex", String.valueOf(start));
        query.put("limit", String.valueOf(PAGE));
        query.put("enableUserData", "true");
        return client.get(connection, "/Items", query);
    }

    private static List<JsonNode> episodes(JsonNode answer) {
        List<JsonNode> episodes = new ArrayList<>();
        for (JsonNode item : answer.path("Items")) {
            if (JellyfinItemMapper.toItem(item).isPresent()) {
                episodes.add(item);
            }
        }
        return episodes;
    }
}
