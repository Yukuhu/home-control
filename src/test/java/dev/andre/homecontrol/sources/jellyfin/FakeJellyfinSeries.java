package dev.andre.homecontrol.sources.jellyfin;

import dev.andre.homecontrol.testsupport.FakeHttpServer;
import dev.andre.homecontrol.testsupport.Request;
import dev.andre.homecontrol.testsupport.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * One TV series in a {@link FakeJellyfinServer} ({@code item-series.json}, {@code series-episodes.json}), and the
 * questions about it, answered as Jellyfin's API does. A search matches an item's own name, so a series' name does not
 * find its episodes, and sorts the matches by sort name before it cuts them to the limit, as Jellyfin 10.11.0 to
 * 10.11.5 do. Next up starts after the last watched episode; it leaves out the episodes the library lacks (virtual
 * ones, which a list has unless the request leaves them out) and a special, season 0, unless Jellyfin knows which
 * season it airs before.
 */
final class FakeJellyfinSeries {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String ITEMS = "Items";
    private static final String ID = "Id";
    private static final String SEASON = "ParentIndexNumber";
    private static final String NUMBER = "IndexNumber";
    private static final String NAME = "Name";
    private static final int SPECIALS = 0;
    private static final Comparator<ObjectNode> BY_NUMBER = Comparator
            .<ObjectNode>comparingInt(episode -> episode.path(SEASON).asInt())
            .thenComparingInt(episode -> episode.path(NUMBER).asInt());
    private static final Comparator<ObjectNode> BY_SORT_NAME = Comparator.comparing(FakeJellyfinSeries::sortName);

    private final ObjectNode series = (ObjectNode) MAPPER.readTree(FakeJellyfinServer.fixture("item-series.json"));
    /** What a list says about each series: without {@code fields}, less than its own page. */
    private final List<ObjectNode> listedSeries = new ArrayList<>();
    private final List<ObjectNode> episodes = new ArrayList<>();
    /** The season every special airs before; null while Jellyfin does not know. */
    private Integer specialsAirBefore;

    FakeJellyfinSeries() {
        MAPPER.readTree(FakeJellyfinServer.fixture("search-series.json")).path(ITEMS)
                .forEach(found -> listedSeries.add((ObjectNode) found));
        MAPPER.readTree(FakeJellyfinServer.fixture("series-episodes.json")).path(ITEMS)
                .forEach(episode -> episodes.add((ObjectNode) episode));
    }

    void answerOn(FakeHttpServer server) {
        String seriesId = series.path(ID).asString();
        server.answer("GET", "/Items", request -> request.query().containsKey("searchTerm"), this::search);
        server.answer("GET", "/Items", request -> seriesId.equals(request.query().get("parentId")), this::children);
        server.answer("GET", "/Shows/NextUp", request -> seriesId.equals(request.query().get("seriesId")), this::nextUp);
        Stream.concat(Stream.of(series), episodes.stream()).forEach(item -> server.answer("GET",
                "/Items/" + item.path(ID).asString(), request -> true, request -> json(item)));
    }

    synchronized void onlyWatched(List<String> episodeIds) {
        for (ObjectNode episode : episodes) {
            ObjectNode userData = (ObjectNode) episode.path("UserData");
            boolean played = episodeIds.contains(episode.path(ID).asString());
            userData.put("Played", played).put("PlayCount", played ? 1 : 0).put("PlaybackPositionTicks", 0);
            userData.remove("PlayedPercentage");
        }
    }

    synchronized void removeEpisodes() {
        episodes.clear();
    }

    synchronized void addSeries(int count, String name) {
        ObjectNode model = listedSeries.getFirst();
        for (int i = 1; i <= count; i++) {
            listedSeries.add(model.deepCopy().put(ID, "%032x".formatted(listedSeries.size())).put(NAME, name + " " + i));
        }
    }

    /** Adds unwatched episodes to {@code season}, after the last one it has. */
    synchronized void addEpisodes(int season, int count, String name) {
        ObjectNode model = episodes.stream().filter(episode -> episode.path(SEASON).asInt() == season).max(BY_NUMBER)
                .orElseThrow();
        int last = model.path(NUMBER).asInt();
        for (int i = 1; i <= count; i++) {
            ObjectNode episode = model.deepCopy().put(ID, "%032x".formatted((season + 1) * 10_000 + i))
                    .put(NAME, name + " " + i).put(NUMBER, last + i);
            ((ObjectNode) episode.path("UserData")).put("Played", false).put("PlayCount", 0).put("PlaybackPositionTicks", 0);
            episodes.add(episode);
        }
    }

    synchronized void specialsAirBefore(int season) {
        specialsAirBefore = season;
    }

    private synchronized Response search(Request request) {
        String term = request.query().get("searchTerm").toLowerCase(Locale.ROOT);
        return list(request, Stream.concat(listedSeries.stream(), episodes.stream()).filter(types(request))
                .filter(item -> item.path(NAME).asString().toLowerCase(Locale.ROOT).contains(term))
                .sorted(BY_SORT_NAME));
    }

    /** An episode sorts by its numbers, "002 - 0005 - The Long Night", and so before every title that begins with a letter. */
    private static String sortName(ObjectNode item) {
        String name = item.path(NAME).asString();
        return "Episode".equals(item.path("Type").asString())
                ? "%03d - %04d - %s".formatted(item.path(SEASON).asInt(), item.path(NUMBER).asInt(), name)
                : name.toLowerCase(Locale.ROOT);
    }

    private synchronized Response children(Request request) {
        boolean virtual = !"Virtual".equals(request.query().get("excludeLocationTypes"));
        return list(request, episodes.stream().filter(types(request)).filter(episode -> virtual || onDisk(episode))
                .filter(episode -> !"IsUnplayed".equals(request.query().get("filters")) || !played(episode))
                .sorted(BY_NUMBER));
    }

    private synchronized Response nextUp(Request request) {
        List<ObjectNode> aired = episodes.stream().filter(FakeJellyfinSeries::onDisk)
                .filter(episode -> !special(episode) || specialsAirBefore != null)
                .sorted(Comparator.comparingInt(this::airsInSeason).thenComparing(BY_NUMBER)).toList();
        int next = 0;
        for (int i = 0; i < aired.size(); i++) {
            if (played(aired.get(i)) && !special(aired.get(i))) {
                next = i + 1;
            }
        }
        boolean resumable = !"false".equals(request.query().get("enableResumable"));
        return list(request, aired.stream().skip(next).filter(episode -> !played(episode)).limit(1)
                .filter(episode -> resumable || episode.path("UserData").path("PlaybackPositionTicks").asLong() == 0));
    }

    private int airsInSeason(ObjectNode episode) {
        return special(episode) ? specialsAirBefore : episode.path(SEASON).asInt();
    }

    private static boolean special(JsonNode episode) {
        return episode.path(SEASON).asInt() == SPECIALS;
    }

    private static boolean onDisk(JsonNode episode) {
        return !"Virtual".equals(episode.path("LocationType").asString());
    }

    private static boolean played(JsonNode episode) {
        return episode.path("UserData").path("Played").asBoolean();
    }

    private static Predicate<ObjectNode> types(Request request) {
        List<String> types = List.of(request.query().getOrDefault("includeItemTypes", "").split(","));
        return item -> types.contains(item.path("Type").asString());
    }

    private static Response list(Request request, Stream<ObjectNode> items) {
        List<ObjectNode> all = items.toList();
        int start = Integer.parseInt(request.query().getOrDefault("startIndex", "0"));
        ObjectNode answer = MAPPER.createObjectNode();
        answer.putArray(ITEMS).addAll(all.stream().skip(start)
                .limit(Long.parseLong(request.query().getOrDefault("limit", String.valueOf(all.size())))).toList());
        return json(answer.put("TotalRecordCount", all.size()).put("StartIndex", start));
    }

    private static Response json(JsonNode body) {
        return Response.json(200, MAPPER.writeValueAsString(body));
    }
}
