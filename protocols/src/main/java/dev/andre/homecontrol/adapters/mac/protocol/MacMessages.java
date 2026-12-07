package dev.andre.homecontrol.adapters.mac.protocol;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/**
 * Protocol v1 wire format: JSON text frames {@code {"type":…}}. Writing is exact; reading is tolerant: unknown
 * types, fields and values from a newer Mac never throw.
 */
final class MacMessages {

    static final JsonMapper JSON = JsonMapper.builder().build();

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

    /** Never throws: anything it cannot read is {@link MacInbound.Ignored}. */
    static MacInbound parse(String text) {
        JsonNode root;
        try {
            root = JSON.readTree(text);
        } catch (JacksonException e) {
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
            return read(type.asString(), root, text);
        } catch (JacksonException e) {
            return new MacInbound.Ignored("unreadable");
        }
    }

    private static MacInbound read(String type, JsonNode root, String text) {
        return switch (type) {
            case "pairPrompt" -> new MacInbound.PairPrompt(text(root, "name"));
            case "paired" -> new MacInbound.PairedMessage(new Paired(text(root, "clientKey"), text(root, "name")));
            case "rejected" -> new MacInbound.Rejected(text(root, "reasonCode"), text(root, "reason"));
            case "welcome" -> welcome(root);
            case "state" -> new MacInbound.StateMessage(state(root));
            case "pong" -> pong(root.path("id"));
            default -> new MacInbound.Ignored("unknown type");
        };
    }

    private static MacInbound pong(JsonNode id) {
        return id.isNumber() && id.canConvertToExactIntegral() && id.canConvertToLong()
                ? new MacInbound.Pong(id.asLong())
                : new MacInbound.Ignored("pong without id");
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
