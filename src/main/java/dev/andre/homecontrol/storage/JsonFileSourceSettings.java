package dev.andre.homecontrol.storage;

import dev.andre.homecontrol.config.Json;
import dev.andre.homecontrol.core.content.SourcePreferences;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * sources.json, version 2. It holds non-secret per-source settings, each source's section being its own settings
 * record as JSON, plus the household's rail and source preferences (D4). Version 1 flattened every section into
 * strings. Its sections wait under {@code unmigrated} until their source reads them and converts them with its own
 * {@code fromVersionOne}, so this store needs no source's types, and a switched-off source's section survives
 * untouched. Secrets never live here; they go in {@link SecretStore}.
 */
public class JsonFileSourceSettings {

    private static final Logger log = LoggerFactory.getLogger(JsonFileSourceSettings.class);

    private static final int VERSION = 2;
    private static final String SOURCES = "sources";
    private static final String UNMIGRATED = "unmigrated";
    private static final String PREFERENCES = "preferences";
    private static final JsonMapper MAPPER = Json.MAPPER;

    /** The whole file. {@code preferences} is null until they are first saved. */
    record Document(Map<String, JsonNode> sources, Map<String, Map<String, String>> unmigrated, JsonNode preferences) {

        static final Document EMPTY = new Document(Map.of(), Map.of(), null);

        Document {
            sources = Collections.unmodifiableMap(new TreeMap<>(sources));
            unmigrated = Collections.unmodifiableMap(new TreeMap<>(unmigrated));
        }

        Document withSource(String id, JsonNode section) {
            Map<String, JsonNode> next = new TreeMap<>(sources);
            next.put(id, section);
            Map<String, Map<String, String>> rest = new TreeMap<>(unmigrated);
            rest.remove(id);
            return new Document(next, rest, preferences);
        }

        Document without(String id) {
            Map<String, JsonNode> next = new TreeMap<>(sources);
            next.remove(id);
            Map<String, Map<String, String>> rest = new TreeMap<>(unmigrated);
            rest.remove(id);
            return new Document(next, rest, preferences);
        }

        Document withPreferences(JsonNode node) {
            return new Document(sources, unmigrated, node);
        }
    }

    private final Path path;
    private final VersionedJsonFile<Document> file;
    /** What the last read of the preferences left out, so that a value is logged once and not on every read. */
    private List<String> leftOut = List.of();

    public JsonFileSourceSettings(Path path) {
        this.path = path;
        this.file = new VersionedJsonFile<>(path, "source settings", VERSION, () -> Document.EMPTY,
                JsonFileSourceSettings::readDocument, JsonFileSourceSettings::writeDocument)
                .migrate(1, JsonFileSourceSettings::versionOneToTwo);
    }

    /**
     * The source's settings, or empty when it has none. A section still in version 1's flat form is converted by
     * {@code fromVersionOne} and stored typed in the same step. A flat section it cannot use is dropped, reading as
     * "not connected".
     */
    public synchronized <T> Optional<T> get(String sourceId, Class<T> type,
                                            Function<Map<String, String>, Optional<T>> fromVersionOne) {
        Document document = file.read();
        JsonNode section = document.sources().get(sourceId);
        if (section != null) {
            return Optional.of(bind(sourceId, section, type));
        }
        Map<String, String> flat = document.unmigrated().get(sourceId);
        if (flat == null) {
            return Optional.empty();
        }
        Optional<T> converted = convert(sourceId, flat, fromVersionOne);
        file.update(current -> converted
                .map(value -> current.withSource(sourceId, MAPPER.valueToTree(value)))
                .orElseGet(() -> current.without(sourceId)));
        return converted;
    }

    private static <T> Optional<T> convert(String sourceId, Map<String, String> flat,
                                           Function<Map<String, String>, Optional<T>> fromVersionOne) {
        try {
            return fromVersionOne.apply(flat);
        } catch (RuntimeException e) {
            // A damaged value (a link, an id) makes the source's own parsing throw; its message would repeat the value,
            // which may be private, so only the section and the kind of failure are named.
            log.warn("The {} section of the source settings could not be read ({}); it reads as not connected",
                    sourceId, e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    public synchronized void put(String sourceId, Object settings) {
        file.update(document -> document.withSource(sourceId, MAPPER.valueToTree(settings)));
    }

    /** True when the source had settings: for one of two callers at once. */
    public synchronized boolean remove(String sourceId) {
        Document document = file.read();
        boolean stored = document.sources().containsKey(sourceId) || document.unmigrated().containsKey(sourceId);
        if (stored) {
            file.update(current -> current.without(sourceId));
        }
        return stored;
    }

    /** Deletes the file. Exists for the shared test context. */
    public synchronized void reset() {
        file.delete();
    }

    /**
     * Empty when nothing was ever saved. What this release does not accept is left out and logged once: a value of the
     * wrong shape, such as a list edited into a text, which costs the field or the entry it is in, and a value of the
     * right shape, such as a streaming service this release does not offer ({@link SourcePreferences#readLeniently}).
     * It stays in the file until {@link #putPreferences} drops it, which keeps a copy of the file first.
     */
    public synchronized Optional<SourcePreferences> preferences() {
        JsonNode node = file.read().preferences();
        if (node == null || node.isNull()) {
            return Optional.empty();
        }
        List<String> refused = new ArrayList<>();
        if (!node.isObject()) {
            refused.add("all of them (not an object)");
        }
        SourcePreferences.LenientRead read = SourcePreferences.readLeniently(
                strings(node, "railOrder", refused),
                strings(node, "hiddenRails", refused),
                strings(node, "disabledSources", refused),
                minutes(node, refused),
                text(node, "locale", refused),
                text(node, "region", refused),
                strings(node, "providers", refused));
        refused.addAll(read.leftOut());
        if (!refused.isEmpty() && !refused.equals(leftOut) && log.isWarnEnabled()) {
            log.warn("Leaving out of the source preferences in {} what this version does not accept: {}. The next "
                    + "change saved on the setup page removes it from the file", path, String.join(", ", refused));
        }
        leftOut = List.copyOf(refused);
        return Optional.of(read.preferences());
    }

    public synchronized void putPreferences(SourcePreferences preferences) {
        ObjectNode node = MAPPER.createObjectNode();
        preferences.railOrder().forEach(node.putArray("railOrder")::add);
        preferences.hiddenRails().forEach(node.putArray("hiddenRails")::add);
        preferences.disabledSources().forEach(node.putArray("disabledSources")::add);
        ObjectNode minutesNode = node.putObject("refreshMinutes");
        preferences.refreshMinutes().forEach(minutesNode::put);
        node.put("locale", preferences.locale());
        node.put("region", preferences.region());
        preferences.providers().forEach(node.putArray("providers")::add);
        if (!leftOut.isEmpty()) {
            file.keepBeforeNextWrite();
        }
        file.update(document -> document.withPreferences(node));
        leftOut = List.of();
    }

    private <T> T bind(String sourceId, JsonNode section, Class<T> type) {
        try {
            return MAPPER.treeToValue(section, type);
        } catch (JacksonException | IllegalArgumentException e) {
            throw new StorageException("Could not read the " + sourceId + " settings in " + path
                    + "; fix or delete that section", e);
        }
    }

    /** The texts in a list; the field, if it is no list, and each other entry are named in {@code refused}. */
    private static List<String> strings(JsonNode preferences, String field, List<String> refused) {
        JsonNode list = preferences.path(field);
        if (isAbsent(list)) {
            return List.of();
        }
        if (!list.isArray()) {
            refused.add(field + " (not a list)");
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (JsonNode element : list) {
            if (element.isString()) {
                values.add(element.asString());
            } else {
                refused.add(field + " " + element);
            }
        }
        return values;
    }

    private static Map<String, Integer> minutes(JsonNode preferences, List<String> refused) {
        String field = "refreshMinutes";
        JsonNode intervals = preferences.path(field);
        if (isAbsent(intervals)) {
            return Map.of();
        }
        if (!intervals.isObject()) {
            refused.add(field + " (not an object)");
            return Map.of();
        }
        Map<String, Integer> values = new LinkedHashMap<>();
        intervals.properties().forEach(interval -> {
            if (interval.getValue().isIntegralNumber()) {
                values.put(interval.getKey(), minutesOrBound(interval.getValue()));
            } else {
                refused.add(field + " \"" + interval.getKey() + "\": " + interval.getValue());
            }
        });
        return values;
    }

    private static String text(JsonNode preferences, String field, List<String> refused) {
        JsonNode value = preferences.path(field);
        if (value.isString()) {
            return value.asString();
        }
        if (!isAbsent(value)) {
            refused.add(field + " " + value);
        }
        return null;
    }

    private static boolean isAbsent(JsonNode value) {
        return value.isMissingNode() || value.isNull();
    }

    /**
     * A whole number past an int's range is past 1440 minutes too. It reads as the int's nearest bound, which
     * {@link SourcePreferences#readLeniently} leaves out and names like any other interval out of range, instead of
     * failing the whole read; the log then names that bound, not the number in the file.
     */
    private static int minutesOrBound(JsonNode value) {
        if (value.canConvertToInt()) {
            return value.asInt();
        }
        return value.bigIntegerValue().signum() < 0 ? Integer.MIN_VALUE : Integer.MAX_VALUE;
    }

    private static Document readDocument(JsonNode root) {
        if (!root.isObject()) {
            throw new IllegalArgumentException("document must be a JSON object");
        }
        Map<String, JsonNode> sources = new TreeMap<>();
        root.path(SOURCES).properties().forEach(field -> sources.put(field.getKey(), field.getValue()));
        Map<String, Map<String, String>> unmigrated = new TreeMap<>();
        root.path(UNMIGRATED).properties().forEach(field -> unmigrated.put(field.getKey(), flat(field.getValue())));
        return new Document(sources, unmigrated, root.get(PREFERENCES));
    }

    private static Map<String, String> flat(JsonNode section) {
        Map<String, String> values = new TreeMap<>();
        section.properties().forEach(field -> values.put(field.getKey(), field.getValue().asString("")));
        return Collections.unmodifiableMap(values);
    }

    private static ObjectNode writeDocument(Document document) {
        ObjectNode root = MAPPER.createObjectNode();
        ObjectNode sources = root.putObject(SOURCES);
        document.sources().forEach(sources::set);
        if (!document.unmigrated().isEmpty()) {
            ObjectNode unmigrated = root.putObject(UNMIGRATED);
            document.unmigrated().forEach((id, values) -> {
                ObjectNode section = unmigrated.putObject(id);
                values.forEach(section::put);
            });
        }
        if (document.preferences() != null) {
            root.set(PREFERENCES, document.preferences());
        }
        return root;
    }

    /** Every flat section waits under "unmigrated" for its source; the preferences keep their shape. */
    private static JsonNode versionOneToTwo(JsonNode v1) {
        if (!v1.isObject()) {
            throw new IllegalArgumentException("document must be a JSON object");
        }
        ObjectNode v2 = MAPPER.createObjectNode();
        v2.putObject(SOURCES);
        JsonNode sections = v1.path(SOURCES);
        if (sections.isObject()) {
            v2.set(UNMIGRATED, sections);
        }
        JsonNode preferences = v1.get(PREFERENCES);
        if (preferences != null) {
            v2.set(PREFERENCES, preferences);
        }
        return v2;
    }
}
