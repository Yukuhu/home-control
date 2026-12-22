package dev.andre.homecontrol.sources.workflows;

import dev.andre.homecontrol.config.Json;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** JSON boundary for encrypted workflow definitions. It never propagates parser excerpts. */
public final class WorkflowCodec {
    private static final int MAX_LENGTH = 16_384;
    private static final String SCHEMA_VERSION_FIELD = "schemaVersion";
    private static final JsonMapper JSON = Json.MAPPER;

    public String encode(WorkflowDefinition definition) {
        validate(definition);
        try {
            String encoded = JSON.writeValueAsString(definition);
            checkLength(encoded);
            return encoded;
        } catch (JacksonException _) {
            throw new WorkflowException(WorkflowException.Stage.WORKFLOW, "definition could not be serialized");
        }
    }

    public WorkflowDefinition decode(String encoded) {
        checkLength(encoded);
        try {
            JsonNode node = JSON.readTree(encoded);
            if (node == null || !node.isObject() || !node.path(SCHEMA_VERSION_FIELD).isInt()) throw unsupported();
            WorkflowDefinition definition = switch (node.path(SCHEMA_VERSION_FIELD).intValue()) {
                case 1 -> WorkflowMigration.toV2(JSON.treeToValue(node, WorkflowMigration.V1Definition.class));
                case WorkflowDefinition.SCHEMA_VERSION -> JSON.treeToValue(node, WorkflowDefinition.class);
                default -> throw unsupported();
            };
            validate(definition);
            return definition;
        } catch (WorkflowException e) {
            throw e;
        } catch (JacksonException | IllegalArgumentException _) {
            throw new WorkflowException(WorkflowException.Stage.WORKFLOW, "definition could not be parsed");
        }
    }

    /** Whether a newer Home Control wrote this: only its version is read, because nothing else of it is known here. */
    static boolean isFromNewerVersion(String encoded) {
        try {
            JsonNode version = JSON.readTree(encoded).path(SCHEMA_VERSION_FIELD);
            return version.isInt() && version.intValue() > WorkflowDefinition.SCHEMA_VERSION;
        } catch (JacksonException _) {
            return false;
        }
    }

    private static WorkflowException unsupported() {
        return new WorkflowException(WorkflowException.Stage.WORKFLOW, "unsupported definition schema");
    }

    private static void validate(WorkflowDefinition definition) {
        if (definition == null || definition.schemaVersion() != WorkflowDefinition.SCHEMA_VERSION) throw unsupported();
        if (definition.id() == null || !definition.id().matches("w-[0-9a-f]{12}")) {
            throw new WorkflowException(WorkflowException.Stage.WORKFLOW, "invalid definition ID");
        }
        if (definition.revision() <= 0) {
            throw new WorkflowException(WorkflowException.Stage.WORKFLOW, "invalid definition revision");
        }
        WorkflowValidator.validateStored(definition.draft());
    }

    private static void checkLength(String encoded) {
        if (encoded == null || encoded.length() > MAX_LENGTH) {
            throw new WorkflowException(WorkflowException.Stage.WORKFLOW, "definition exceeds storage limit");
        }
    }
}
