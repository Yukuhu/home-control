package dev.andre.homecontrol.sources.sports.settings;

import dev.andre.homecontrol.config.Json;
import dev.andre.homecontrol.core.content.StreamingProviders;
import dev.andre.homecontrol.storage.VersionedJsonFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.MissingNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * {@code sports.json}, version 1: calendars, the TheSportsDB key kind and competitions, never the calendar URL. Read
 * once, then served from memory and written through.
 */
public class JsonFileSportsStore {

    private static final String TIME_ZONE = "timeZone";
    private static final String PROVIDER = "provider";
    private static final String ADDED_AT = "addedAt";
    private static final String SPORT = "sport";
    private static final String COUNTRY = "country";
    private static final String BADGE = "badge";
    private static final String CALENDARS = "calendars";
    private static final String COMPETITIONS = "competitions";

    private static final Logger log = LoggerFactory.getLogger(JsonFileSportsStore.class);

    private static final int VERSION = 1;
    private static final Pattern CALENDAR_ID = Pattern.compile("^c-[0-9a-f]{12}$");
    private static final Pattern LEAGUE_ID = Pattern.compile("^\\d{1,9}$");
    private static final int MAX_LABEL = 80;
    private static final int MAX_HOST = 253;
    private static final int MAX_NAME = 120;
    private static final int MAX_FIELD = 60;

    private static final JsonMapper MAPPER = Json.MAPPER;

    private final VersionedJsonFile<SportsSettings> file;

    public JsonFileSportsStore(Path path) {
        this.file = new VersionedJsonFile<>(path, "sports settings", VERSION, SportsSettings::empty,
                this::readSettings, JsonFileSportsStore::writeSettings);
    }

    public synchronized SportsSettings load() {
        return file.read();
    }

    public synchronized void save(SportsSettings settings) {
        file.write(settings);
    }

    /** What cannot be used is skipped with a warning; the file is kept once before a save would delete it. */
    private SportsSettings readSettings(JsonNode root) {
        if (!root.isObject()) {
            throw new IllegalArgumentException("document must be a JSON object");
        }
        String timeZone = timeZone(root.path(TIME_ZONE));
        List<SportsSettings.CalendarEntry> calendars = calendars(list(root, CALENDARS));

        JsonNode tsdb = root.path("theSportsDb");
        SportsSettings.KeyKind keyKind = "personal".equals(tsdb.path("key").asString(""))
                ? SportsSettings.KeyKind.PERSONAL : SportsSettings.KeyKind.FREE;
        List<SportsSettings.CompetitionEntry> competitions = competitions(list(tsdb, COMPETITIONS));

        return new SportsSettings(timeZone, calendars, keyKind, competitions);
    }

    /** The entries under {@code name}: none when it is absent, and none of anything that is not a list of them. */
    private JsonNode list(JsonNode parent, String name) {
        JsonNode node = parent.path(name);
        if (node.isArray() || node.isMissingNode() || node.isNull()) {
            return node;
        }
        log.warn("Skipping the sports {}: they are not a JSON array", name);
        file.keepBeforeNextWrite();
        return MissingNode.getInstance();
    }

    private String timeZone(JsonNode node) {
        if (!node.isString()) {
            return null;
        }
        String value = node.asString();
        if (SportsTimeZones.parse(value).isPresent()) {
            return value;
        }
        if (!value.isBlank()) {
            log.warn("Dropping unreadable sports time zone {}", value);
            file.keepBeforeNextWrite();
        }
        return null;
    }

    /** Valid entries in file order; a repeated id keeps its first entry. */
    private List<SportsSettings.CalendarEntry> calendars(JsonNode entries) {
        List<SportsSettings.CalendarEntry> calendars = new ArrayList<>();
        Set<String> seenCalendarIds = new HashSet<>();
        int index = 0;
        for (JsonNode entry : entries) {
            SportsSettings.CalendarEntry parsed = parseCalendar(entry, index);
            if (parsed != null && seenCalendarIds.add(parsed.id())) {
                calendars.add(parsed);
            } else if (parsed != null) {
                log.warn("Skipping sports calendar at index {}: its id is taken by an earlier one", index);
            }
            index++;
        }
        if (calendars.size() < index) {
            file.keepBeforeNextWrite();
        }
        return calendars;
    }

    /** Valid entries in file order; a repeated league id keeps its first entry. */
    private List<SportsSettings.CompetitionEntry> competitions(JsonNode entries) {
        List<SportsSettings.CompetitionEntry> competitions = new ArrayList<>();
        Set<String> seenLeagueIds = new HashSet<>();
        int index = 0;
        for (JsonNode entry : entries) {
            SportsSettings.CompetitionEntry parsed = parseCompetition(entry, index);
            if (parsed != null && seenLeagueIds.add(parsed.leagueId())) {
                competitions.add(parsed);
            } else if (parsed != null) {
                log.warn("Skipping sports competition at index {}: its league is named by an earlier one", index);
            }
            index++;
        }
        if (competitions.size() < index) {
            file.keepBeforeNextWrite();
        }
        return competitions;
    }

    private SportsSettings.CalendarEntry parseCalendar(JsonNode entry, int index) {
        String id = entry.path("id").asString("");
        String label = entry.path("label").asString("").strip();
        if (label.length() > MAX_LABEL) {
            label = label.substring(0, MAX_LABEL); // an older version kept a long host as the label uncut
        }
        String host = entry.path("host").asString("").strip();
        if (!CALENDAR_ID.matcher(id).matches() || label.isEmpty() || host.isEmpty() || host.length() > MAX_HOST) {
            log.warn("Skipping sports calendar at index {}: invalid fields", index);
            return null;
        }
        String provider = provider(entry.path(PROVIDER), "calendar", index);
        Instant addedAt = addedAt(entry.path(ADDED_AT));
        return new SportsSettings.CalendarEntry(id, label, host, provider, addedAt);
    }

    private SportsSettings.CompetitionEntry parseCompetition(JsonNode entry, int index) {
        String leagueId = entry.path("leagueId").asString("");
        if (!LEAGUE_ID.matcher(leagueId).matches()) {
            log.warn("Skipping sports competition at index {}: invalid leagueId", index);
            return null;
        }
        String name = entry.path("name").asString("").strip();
        if (name.isEmpty() || name.length() > MAX_NAME) {
            name = "Competition " + leagueId;
        }
        String sport = shortField(entry.path(SPORT));
        String country = shortField(entry.path(COUNTRY));
        URI badge = absoluteHttps(entry.path(BADGE));
        String provider = provider(entry.path(PROVIDER), "competition", index);
        Instant addedAt = addedAt(entry.path(ADDED_AT));
        return new SportsSettings.CompetitionEntry(leagueId, name, sport, country, badge, provider, addedAt);
    }

    private static String shortField(JsonNode node) {
        if (!node.isString()) {
            return null;
        }
        String value = node.asString().strip();
        return value.isEmpty() || value.length() > MAX_FIELD ? null : value;
    }

    private static URI absoluteHttps(JsonNode node) {
        if (!node.isString()) {
            return null;
        }
        String raw = node.asString();
        if (!raw.startsWith("https://")) {
            return null;
        }
        try {
            return new URI(raw);
        } catch (URISyntaxException _) {
            return null;
        }
    }

    /** The entry stays without a service this version does not know, such as one of a newer release. */
    private String provider(JsonNode node, String entry, int index) {
        if (!node.isString()) {
            return null;
        }
        String value = node.asString();
        if (StreamingProviders.KNOWN.containsKey(value)) {
            return value;
        }
        if (!value.isBlank()) {
            log.warn("Dropping the streaming service {} of the sports {} at index {}: this version does not know it",
                    value, entry, index);
            file.keepBeforeNextWrite();
        }
        return null;
    }

    private static Instant addedAt(JsonNode node) {
        if (!node.isString()) {
            return Instant.EPOCH;
        }
        try {
            return Instant.parse(node.asString());
        } catch (DateTimeParseException _) {
            return Instant.EPOCH;
        }
    }

    private static ObjectNode writeSettings(SportsSettings settings) {
        ObjectNode root = MAPPER.createObjectNode();
        putOrNull(root, TIME_ZONE, settings.timeZone());
        ArrayNode calendarsNode = root.putArray(CALENDARS);
        for (SportsSettings.CalendarEntry entry : settings.calendars()) {
            writeCalendar(calendarsNode.addObject(), entry);
        }
        ObjectNode tsdb = root.putObject("theSportsDb");
        tsdb.put("key", settings.keyKind() == SportsSettings.KeyKind.PERSONAL ? "personal" : "free");
        ArrayNode competitionsNode = tsdb.putArray(COMPETITIONS);
        for (SportsSettings.CompetitionEntry entry : settings.competitions()) {
            writeCompetition(competitionsNode.addObject(), entry);
        }
        return root;
    }

    private static void writeCalendar(ObjectNode node, SportsSettings.CalendarEntry entry) {
        node.put("id", entry.id());
        node.put("label", entry.label());
        node.put("host", entry.host());
        putOrNull(node, PROVIDER, entry.provider());
        node.put(ADDED_AT, entry.addedAt().toString());
    }

    private static void writeCompetition(ObjectNode node, SportsSettings.CompetitionEntry entry) {
        node.put("leagueId", entry.leagueId());
        node.put("name", entry.name());
        putOrNull(node, SPORT, entry.sport());
        putOrNull(node, COUNTRY, entry.country());
        putOrNull(node, BADGE, entry.badge() == null ? null : entry.badge().toString());
        putOrNull(node, PROVIDER, entry.provider());
        node.put(ADDED_AT, entry.addedAt().toString());
    }

    private static void putOrNull(ObjectNode node, String name, String value) {
        if (value == null) {
            node.putNull(name);
        } else {
            node.put(name, value);
        }
    }
}
