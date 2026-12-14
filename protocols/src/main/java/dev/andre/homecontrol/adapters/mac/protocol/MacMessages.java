package dev.andre.homecontrol.adapters.mac.protocol;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Protocol v1 wire format: JSON text frames {@code {"type":…}}. Writing is exact; reading is tolerant: unknown
 * types, fields and values from a newer Mac never throw.
 */
final class MacMessages {

    static final JsonMapper JSON = JsonMapper.builder().build();

    /** Protocol v1's rules for a source (and a route), an item and a row's key. */
    private static final Pattern SOURCE = Pattern.compile("[a-z0-9.-]{1,32}");
    private static final Pattern RAIL_KEY = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final int MAX_ITEM = 256;
    /** A Jellyfin id as the Mac sends it: hex digits, with or without dashes. */
    private static final Pattern JELLYFIN_ID = Pattern.compile("[0-9a-fA-F-]{1,64}");
    private static final Pattern QUICK_CONNECT_CODE = Pattern.compile("[0-9]{1,16}");

    private MacMessages() {
    }

    static String hello(Hello hello) {
        ObjectNode message = JSON.createObjectNode();
        message.put("type", "hello");
        message.put("protocol", 1);
        message.putObject("hc").put("version", hello.hcVersion());
        ArrayNode features = message.putArray("features");
        hello.features().forEach(features::add);
        message.put("deviceName", hello.deviceName());
        if (hello.clientKey() != null) {
            message.put("clientKey", hello.clientKey());
        }
        return JSON.writeValueAsString(message);
    }

    static String key(String key, String press) {
        ObjectNode message = JSON.createObjectNode();
        message.put("type", "key");
        message.put("key", key);
        message.put("press", press);
        return JSON.writeValueAsString(message);
    }

    static String openLink(String uri) {
        ObjectNode message = JSON.createObjectNode();
        message.put("type", "openLink");
        message.put("uri", uri);
        return JSON.writeValueAsString(message);
    }

    static String ping(long id) {
        ObjectNode message = JSON.createObjectNode();
        message.put("type", "ping");
        message.put("id", id);
        return JSON.writeValueAsString(message);
    }

    static String feedSnapshot(long version, List<MacFeedRail> rails) {
        ObjectNode message = JSON.createObjectNode();
        message.put("type", "feed.snapshot");
        message.put("version", version);
        ArrayNode list = message.putArray("rails");
        rails.forEach(rail -> list.add(rail(rail)));
        return JSON.writeValueAsString(message);
    }

    static String feedRail(long version, MacFeedRail rail) {
        ObjectNode message = JSON.createObjectNode();
        message.put("type", "feed.rail");
        message.put("version", version);
        message.set("rail", rail(rail));
        return JSON.writeValueAsString(message);
    }

    static String answer(MacAnswer answer) {
        ObjectNode message = JSON.createObjectNode();
        switch (answer) {
            case MacAnswer.PlayResult result -> {
                message.put("type", "playResult");
                message.put("id", result.id());
                message.put("ok", result.ok());
                putIfPresent(message, "route", result.route());
                putIfPresent(message, "service", result.service());
                putIfPresent(message, "reasonCode", result.reasonCode());
                putIfPresent(message, "reason", result.reason());
            }
            case MacAnswer.PreviewResult result -> {
                message.put("type", "previewResult");
                message.put("id", result.id());
                message.put("playable", result.playable());
                putIfPresent(message, "route", result.route());
                putIfPresent(message, "label", result.label());
            }
            case MacAnswer.RefreshResult result -> {
                message.put("type", "refreshResult");
                message.put("id", result.id());
                message.put("ok", result.ok());
                putIfPresent(message, "reasonCode", result.reasonCode());
                putIfPresent(message, "reason", result.reason());
            }
        }
        return JSON.writeValueAsString(message);
    }

    static String jellyfin(String serverUrl, String serverId, String userId) {
        ObjectNode message = JSON.createObjectNode();
        message.put("type", "jellyfin");
        message.put("serverUrl", serverUrl);
        message.put("serverId", serverId);
        message.put("userId", userId);
        return JSON.writeValueAsString(message);
    }

    static String quickConnectResult(MacQuickConnectResult result) {
        ObjectNode message = JSON.createObjectNode();
        message.put("type", "jellyfinQuickConnectResult");
        message.put("id", result.id());
        message.put("ok", result.ok());
        putIfPresent(message, "reasonCode", result.reasonCode());
        putIfPresent(message, "reason", result.reason());
        return JSON.writeValueAsString(message);
    }

    private static ObjectNode rail(MacFeedRail rail) {
        ObjectNode node = JSON.createObjectNode();
        node.put("key", rail.key());
        node.put("title", rail.title());
        node.put("status", rail.status());
        putIfPresent(node, "error", rail.error());
        putIfPresent(node, "source", rail.source());
        ArrayNode items = node.putArray("items");
        rail.items().forEach(tile -> items.add(tile(tile)));
        return node;
    }

    private static ObjectNode tile(MacFeedTile tile) {
        ObjectNode node = JSON.createObjectNode();
        node.put("source", tile.source());
        node.put("item", tile.item());
        node.put("kind", tile.kind());
        node.put("title", tile.title());
        putIfPresent(node, "subtitle", tile.subtitle());
        putIfPresent(node, "artwork", tile.artwork());
        putIfPresent(node, "backdrop", tile.backdrop());
        if (tile.progress() != null) {
            node.put("progress", tile.progress());
        }
        putIfPresent(node, "startsAt", tile.startsAt() == null ? null : tile.startsAt().toString());
        putIfPresent(node, "endsAt", tile.endsAt() == null ? null : tile.endsAt().toString());
        putIfPresent(node, "service", tile.service());
        node.put("playableHere", tile.playableHere());
        putIfPresent(node, "hintKey", tile.hintKey());
        return node;
    }

    private static void putIfPresent(ObjectNode node, String field, String value) {
        if (value != null) {
            node.put(field, value);
        }
    }

    /** Never throws: anything it cannot read is {@link MacInbound.Ignored}. */
    static MacInbound parse(String text) {
        JsonNode root;
        try {
            root = JSON.readTree(text);
        } catch (JacksonException _) {
            return new MacInbound.Ignored("not JSON");
        }
        if (root == null || !root.isObject()) {
            return new MacInbound.Ignored("not an object");
        }
        JsonNode type = root.get("type");
        if (type == null || !type.isString()) {
            return new MacInbound.Ignored("no type");
        }
        try {
            return read(type.asString(), root);
        } catch (JacksonException _) {
            return new MacInbound.Ignored("unreadable");
        }
    }

    private static MacInbound read(String type, JsonNode root) {
        return switch (type) {
            case "pairPrompt" -> new MacInbound.PairPrompt(text(root, "name"));
            case "paired" -> new MacInbound.PairedMessage(new Paired(text(root, "clientKey"), text(root, "name")));
            case "rejected" -> new MacInbound.Rejected(text(root, "reasonCode"), text(root, "reason"));
            case "welcome" -> welcome(root);
            case "state" -> new MacInbound.StateMessage(state(root));
            case "pong" -> pong(root.path("id"));
            case "play", "preview", "refresh" -> request(type, root);
            case "jellyfinQuickConnect" -> quickConnect(root);
            case "jellyfinClient" -> jellyfinClient(root);
            default -> new MacInbound.Ignored("unknown type");
        };
    }

    private static MacInbound pong(JsonNode id) {
        return id.isNumber() && id.canConvertToExactIntegral() && id.canConvertToLong()
                ? new MacInbound.Pong(id.asLong())
                : new MacInbound.Ignored("pong without id");
    }

    /** A request that breaks protocol v1's rules is ignored, and the Mac's wait for its answer times out. */
    private static MacInbound request(String type, JsonNode root) {
        JsonNode id = root.path("id");
        String source = text(root, "source");
        if (!id.isNumber() || !id.canConvertToExactIntegral() || !id.canConvertToLong() || source == null
                || !SOURCE.matcher(source).matches()) {
            return new MacInbound.Ignored(type + " without a valid id or source");
        }
        if ("refresh".equals(type)) {
            String rail = text(root, "rail");
            return rail != null && RAIL_KEY.matcher(rail).matches()
                    ? new MacInbound.RequestMessage(new MacRequest.Refresh(id.asLong(), source, rail))
                    : new MacInbound.Ignored("refresh without a valid rail");
        }
        String item = text(root, "item");
        if (item == null || item.isEmpty() || item.codePointCount(0, item.length()) > MAX_ITEM) {
            return new MacInbound.Ignored(type + " without a valid item");
        }
        return new MacInbound.RequestMessage("play".equals(type)
                ? new MacRequest.Play(id.asLong(), source, item, "start".equals(text(root, "from")))
                : new MacRequest.Preview(id.asLong(), source, item));
    }

    /** The reason never repeats the code: it is a secret for as long as it can be approved. */
    private static MacInbound quickConnect(JsonNode root) {
        JsonNode id = root.path("id");
        String code = text(root, "code");
        return id.isNumber() && id.canConvertToExactIntegral() && id.canConvertToLong() && code != null
                && QUICK_CONNECT_CODE.matcher(code).matches()
                ? new MacInbound.QuickConnectMessage(new MacQuickConnect(id.asLong(), code))
                : new MacInbound.Ignored("jellyfinQuickConnect without a valid id or code");
    }

    private static MacInbound jellyfinClient(JsonNode root) {
        String deviceId = text(root, "deviceId");
        String userId = text(root, "userId");
        return deviceId != null && JELLYFIN_ID.matcher(deviceId).matches() && userId != null
                && JELLYFIN_ID.matcher(userId).matches()
                ? new MacInbound.JellyfinClientMessage(new MacJellyfinClient(deviceId, userId))
                : new MacInbound.Ignored("jellyfinClient without a valid device or user id");
    }

    private static MacInbound welcome(JsonNode root) {
        JsonNode mmc = root.path("mmc");
        List<String> features = new ArrayList<>();
        for (JsonNode feature : root.path("features")) {
            if (feature.isString()) {
                features.add(feature.asString());
            }
        }
        return new MacInbound.WelcomeMessage(new Welcome(
                root.path("protocol").asInt(0), text(mmc, "version"), text(mmc, "name"), List.copyOf(features)));
    }

    private static MacState state(JsonNode root) {
        JsonNode playing = root.path("nowPlaying");
        MacNowPlaying nowPlaying = playing.isObject()
                ? new MacNowPlaying(text(playing, "title"), text(playing, "state"),
                        seconds(playing, "position"), seconds(playing, "duration"))
                : null;
        return new MacState(text(root, "currentApp"), "on".equals(text(root, "power")), nowPlaying);
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isString() ? value.asString() : null;
    }

    /** A finite number, else null: a huge literal reads as Infinity, or is out of range for a double. */
    private static Double seconds(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isNumber()) {
            return null;
        }
        double seconds = value.asDouble(Double.NaN);
        return Double.isFinite(seconds) ? seconds : null;
    }
}
