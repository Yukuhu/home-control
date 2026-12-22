package dev.andre.homecontrol.storage;

import dev.andre.homecontrol.config.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;
import java.util.function.UnaryOperator;

/**
 * One JSON document under /data with a schema version. It is read once and cached, and migrated forward step by step
 * on that first read, keeping the original once as {@code <name>.v<n>.json}. Its store, the single writer, writes it
 * whole through {@link AtomicFiles}. A file from a newer Home Control is refused, never guessed at. {@code T} must be
 * immutable: the snapshot is handed out as it is. A store that skips an entry it cannot use calls
 * {@link #keepBeforeNextWrite()}, so that its next write does not delete the entry for good.
 */
public final class VersionedJsonFile<T> {

    private static final Logger log = LoggerFactory.getLogger(VersionedJsonFile.class);

    private static final String VERSION_FIELD = "version";
    private static final String JSON = ".json";
    private static final JsonMapper MAPPER = Json.MAPPER;

    private final Path file;
    private final String description;
    private final int version;
    private final Supplier<T> empty;
    private final Function<JsonNode, T> reader;
    private final Function<T, ObjectNode> writer;
    private final Map<Integer, UnaryOperator<JsonNode>> steps = new HashMap<>();
    private ToIntFunction<JsonNode> versionOf = VersionedJsonFile::versionField;
    private UnaryOperator<JsonNode> redact = UnaryOperator.identity();
    private T snapshot;
    /** Set while the file holds something its store left out, until a write has dropped it. */
    private boolean keepBeforeWrite;
    /** What was last copied, until a write succeeds: one that fails after the copy and is tried again needs no other. */
    private byte[] kept;

    /**
     * {@code description} names the document in messages ("the device registry"). {@code reader} turns the current
     * version's document into a value and throws {@link IllegalArgumentException} for one it cannot use;
     * {@code writer} turns a value back into the document, without the version, which is added here.
     */
    public VersionedJsonFile(Path file, String description, int version, Supplier<T> empty,
                             Function<JsonNode, T> reader, Function<T, ObjectNode> writer) {
        this.file = file;
        this.description = description;
        this.version = version;
        this.empty = empty;
        this.reader = reader;
        this.writer = writer;
    }

    /** Registers the step from version {@code from} to {@code from + 1}, as a JSON tree. */
    public VersionedJsonFile<T> migrate(int from, UnaryOperator<JsonNode> step) {
        steps.put(from, step);
        return this;
    }

    /** For files that predate the version field: how to tell their version from their content. */
    public VersionedJsonFile<T> versionOf(ToIntFunction<JsonNode> lookup) {
        this.versionOf = lookup;
        return this;
    }

    /**
     * What the backup of an older version leaves out, such as credentials the new version keeps encrypted elsewhere.
     * Given a copy of the original tree; a backup it does not change keeps the original bytes.
     */
    public VersionedJsonFile<T> redactBackup(UnaryOperator<JsonNode> redaction) {
        this.redact = redaction;
        return this;
    }

    /** The {@code version} field of an object, or -1 when it has none. */
    public static int versionField(JsonNode root) {
        JsonNode field = root.path(VERSION_FIELD);
        return root.isObject() && field.isIntegralNumber() ? field.asInt() : -1;
    }

    public Path file() {
        return file;
    }

    public synchronized T read() {
        if (snapshot == null) {
            snapshot = load();
        }
        return snapshot;
    }

    public synchronized T update(UnaryOperator<T> change) {
        T next = change.apply(read());
        write(next);
        return next;
    }

    /**
     * For a store that leaves something of the document out, called from its reader or before a write that drops it:
     * the file as it is now is kept once, as {@code <name>.rejected-<epoch second>.json}, before the next write. A
     * file that is only read is not copied, and a write that cannot make the copy fails and changes nothing. Asking
     * again before a write that failed is tried again makes no second copy of the same content.
     */
    public synchronized void keepBeforeNextWrite() {
        keepBeforeWrite = true;
    }

    public synchronized void write(T value) {
        if (keepBeforeWrite) {
            keepRejected();
        }
        ObjectNode document = MAPPER.createObjectNode();
        document.put(VERSION_FIELD, version);
        writer.apply(value).properties().forEach(field -> {
            if (!VERSION_FIELD.equals(field.getKey())) {
                document.set(field.getKey(), field.getValue());
            }
        });
        try {
            AtomicFiles.write(file, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(document), true);
        } catch (IOException | JacksonException e) {
            throw new StorageException("Could not write " + description + " to " + file
                    + "; check that /data is bind-mounted and writable", e);
        }
        snapshot = value;
        nothingToKeep();
    }

    private void nothingToKeep() {
        keepBeforeWrite = false;
        kept = null;
    }

    /** Removes the file and forgets the snapshot. Exists for the shared test context. */
    public synchronized void delete() {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            throw new StorageException("Could not delete " + file, e);
        }
        snapshot = null;
        nothingToKeep();
    }

    private T load() {
        if (!Files.exists(file)) {
            return empty.get();
        }
        byte[] original;
        JsonNode root;
        try {
            original = Files.readAllBytes(file);
            root = MAPPER.readTree(original);
        } catch (IOException | JacksonException e) {
            throw unreadable(e);
        }
        int found = root == null ? -1 : versionOf.applyAsInt(root);
        if (found > version) {
            throw new StorageException(description + " in " + file + " was written by a newer Home Control (version "
                    + found + "); upgrade Home Control or restore a backup");
        }
        T value;
        try {
            JsonNode migrated = root;
            for (int from = found; from < version; from++) {
                UnaryOperator<JsonNode> step = steps.get(from);
                if (step == null) {
                    throw new IllegalArgumentException("no migration from version " + from);
                }
                migrated = step.apply(migrated);
            }
            value = reader.apply(migrated);
        } catch (StorageException e) {
            throw e;
        } catch (RuntimeException e) {
            throw unreadable(e);
        }
        if (found < version) {
            backUp(original, root, found);
            write(value);
        }
        return value;
    }

    /** One-way migrations: the original is kept once for a rollback. An existing backup is the older, so it stays. */
    private void backUp(byte[] original, JsonNode root, int from) {
        Path backup = sibling("v" + from);
        if (Files.exists(backup)) {
            return;
        }
        try {
            copy(original, root, backup);
        } catch (IOException e) {
            throw new StorageException("Could not keep " + file + " as " + backup
                    + " before migrating it; check that /data is bind-mounted and writable", e);
        }
    }

    /** Every such copy is new: an earlier one holds entries of its own, so a taken name moves on to the next second. */
    private void keepRejected() {
        if (!Files.exists(file)) {
            return;
        }
        long second = Instant.now().getEpochSecond();
        Path copy = sibling("rejected-" + second);
        while (Files.exists(copy)) {
            second++;
            copy = sibling("rejected-" + second);
        }
        try {
            byte[] original = Files.readAllBytes(file);
            if (Arrays.equals(original, kept)) {
                return;
            }
            copy(original, MAPPER.readTree(original), copy);
            kept = original;
        } catch (JacksonException e) {
            throw unreadable(e); // edited since it was read, and the edit is as much worth keeping
        } catch (IOException e) {
            throw new StorageException("Could not keep " + file + " as " + copy
                    + " before the first change to it; check that /data is bind-mounted and writable", e);
        }
        log.warn("{} held something this version cannot use; it is kept as {} before the change that leaves it out",
                file, copy);
    }

    /** {@code <name>.<label>.json}, beside the file. */
    private Path sibling(String label) {
        String name = file.getFileName().toString();
        String base = name.endsWith(JSON) ? name.substring(0, name.length() - JSON.length()) : name;
        return file.resolveSibling(base + "." + label + JSON);
    }

    /** The original bytes, unless there is something in them that a copy leaves out ({@link #redactBackup}). */
    private void copy(byte[] original, JsonNode root, Path target) throws IOException {
        JsonNode redacted = redact.apply(root.deepCopy());
        byte[] bytes = redacted.equals(root)
                ? original : MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(redacted);
        AtomicFiles.write(target, bytes, false);
    }

    private StorageException unreadable(Exception cause) {
        return new StorageException("Could not read " + description + " in " + file + "; fix or delete it", cause);
    }
}
