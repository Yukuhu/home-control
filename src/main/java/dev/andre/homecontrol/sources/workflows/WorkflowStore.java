package dev.andre.homecontrol.sources.workflows;

import dev.andre.homecontrol.security.LoginContext;
import dev.andre.homecontrol.security.LoginService;
import dev.andre.homecontrol.storage.SecretStore;
import org.springframework.context.ApplicationEventPublisher;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/** Encrypted workflow definitions and the revision boundary used by catalog and Cast dispatch. */
public final class WorkflowStore {
    private static final String PREFIX = "workflow.";
    private static final int MAX_WORKFLOWS = 50;
    private static final int ID_ATTEMPTS = 128;
    private static final int LOCK_STRIPE_COUNT = 64;
    private static final String CHANGED = "Workflow changed; reopen this item";
    private static final String INVALID = "Stored definition cannot be loaded";

    private final SecretStore secrets;
    private final LoginService login;
    private final WorkflowCodec codec;
    private final ApplicationEventPublisher events;
    private final SecureRandom random;
    /** Serializes snapshot replacement and identity/capacity allocation. */
    private final ReentrantLock writes = new ReentrantLock();
    /** A bounded set of locks also covers the final dispatch callback. */
    private final ReentrantLock[] stripes = new ReentrantLock[LOCK_STRIPE_COUNT];
    // Immutable snapshot replaced wholesale under writes; readers only need visibility, never a read-modify-write.
    @SuppressWarnings("java:S3077")
    private volatile Snapshot snapshot;

    public WorkflowStore(SecretStore secrets, LoginService login, WorkflowCodec codec,
                         ApplicationEventPublisher events, SecureRandom random) {
        this.secrets = secrets;
        this.login = login;
        this.codec = codec;
        this.events = events;
        this.random = random;
        for (int i = 0; i < stripes.length; i++) stripes[i] = new ReentrantLock();
        this.snapshot = load();
    }

    public List<WorkflowDefinition> all() {
        List<WorkflowDefinition> result = new ArrayList<>(snapshot.definitions.values());
        result.sort(Comparator.comparing(WorkflowDefinition::id));
        return List.copyOf(result);
    }

    /** The damaged definitions, by the id {@link #removeInvalid} takes. */
    public Map<String, String> problems() {
        return snapshot.problems;
    }

    /**
     * The ids of the definitions that a newer Home Control wrote, as after a rollback. They are not damaged: that
     * release still reads them, so nothing here changes or removes them.
     */
    public Set<String> fromNewerVersion() {
        return snapshot.fromNewerVersion;
    }

    public Optional<WorkflowDefinition> find(String id) {
        return Optional.ofNullable(snapshot.definitions.get(id));
    }

    /**
     * Reads the definitions from the secrets again; this store otherwise reads them only when it is created. Exists
     * for the shared test context, which removes every secret between test classes.
     */
    public void reload() {
        writes.lock();
        try {
            snapshot = load();
        } finally {
            writes.unlock();
        }
        changed();
    }

    public WorkflowDefinition create(WorkflowDraft draft, String password, String confirmation,
                                     LoginContext context) {
        WorkflowDefinition created;
        writes.lock();
        try {
            Snapshot current = snapshot;
            context.requireLogin();
            if (current.keys.size() >= MAX_WORKFLOWS) {
                throw new WorkflowException(WorkflowException.Stage.WORKFLOW, "workflow limit reached");
            }
            String id = newId(current.keys);
            created = new WorkflowDefinition(WorkflowDefinition.SCHEMA_VERSION, id, 1, draft);
            String encoded = codec.encode(created);
            login.storeSecrets(Map.of(secretName(id), encoded), password, confirmation, context);
            snapshot = current.withCreated(created);
        } finally {
            writes.unlock();
        }
        changed(created.id());
        return created;
    }

    public WorkflowDefinition update(String id, long expectedRevision, WorkflowDraft draft,
                                     LoginContext context) {
        String key = secretName(id);
        WorkflowDefinition updated;
        ReentrantLock stripe = stripe(id);
        stripe.lock();
        try {
            writes.lock();
            try {
                context.requireLogin();
                Snapshot current = snapshot;
                WorkflowDefinition previous = currentDefinition(current, id, expectedRevision);
                updated = new WorkflowDefinition(WorkflowDefinition.SCHEMA_VERSION, id, nextRevision(previous.revision()), draft);
                String encoded = codec.encode(updated);
                login.storeSecrets(Map.of(key, encoded), null, null, context);
                snapshot = current.withUpdated(updated);
            } finally {
                writes.unlock();
            }
        } finally {
            stripe.unlock();
        }
        changed(id);
        return updated;
    }

    public void setEnabled(String id, long expectedRevision, boolean enabled, LoginContext context) {
        String key = secretName(id);
        ReentrantLock stripe = stripe(id);
        stripe.lock();
        try {
            writes.lock();
            try {
                context.requireLogin();
                Snapshot current = snapshot;
                WorkflowDefinition previous = currentDefinition(current, id, expectedRevision);
                WorkflowDraft draft = previous.draft();
                WorkflowDraft changedDraft = draft.withEnabled(enabled);
                WorkflowDefinition updated = new WorkflowDefinition(WorkflowDefinition.SCHEMA_VERSION, id, nextRevision(previous.revision()), changedDraft);
                String encoded = codec.encode(updated);
                login.storeSecrets(Map.of(key, encoded), null, null, context);
                snapshot = current.withUpdated(updated);
            } finally {
                writes.unlock();
            }
        } finally {
            stripe.unlock();
        }
        changed(id);
    }

    public void remove(String id, long expectedRevision, LoginContext context) {
        String key = secretName(id);
        ReentrantLock stripe = stripe(id);
        stripe.lock();
        try {
            writes.lock();
            try {
                context.requireLogin();
                Snapshot current = snapshot;
                currentDefinition(current, id, expectedRevision);
                login.removeSecrets(List.of(key));
                snapshot = current.without(id, key);
            } finally {
                writes.unlock();
            }
        } finally {
            stripe.unlock();
        }
        changed(id);
    }

    /** Removes only a key displayed by problems(), without interpreting its damaged value. */
    public void removeInvalid(String id, LoginContext context) {
        if (id == null) throw new IllegalArgumentException("Unknown workflow");
        ReentrantLock stripe = stripe(id);
        stripe.lock();
        try {
            writes.lock();
            try {
                context.requireLogin();
                Snapshot current = snapshot;
                String key = current.invalidKeys.get(id);
                if (key == null) throw new IllegalArgumentException("Unknown workflow");
                login.removeSecrets(List.of(key));
                snapshot = current.without(id, key);
            } finally {
                writes.unlock();
            }
        } finally {
            stripe.unlock();
        }
        changed(id);
    }

    /**
     * Keeps an authorized catalog publication or final Cast dispatch atomic with edits/removal.
     * The callback must not fetch upstream data or invoke store mutation methods.
     */
    public void ifCurrent(String id, long revision, Runnable operation) {
        ReentrantLock stripe = stripe(id);
        stripe.lock();
        try {
            WorkflowDefinition definition = snapshot.definitions.get(id);
            if (definition == null || definition.revision() != revision || !definition.draft().enabled()) {
                throw changedWorkflow();
            }
            operation.run();
        } finally {
            stripe.unlock();
        }
    }

    static String secretName(String id) {
        if (id == null || !id.matches("w-[0-9a-f]{12}")) {
            throw new IllegalArgumentException("Unknown workflow");
        }
        return PREFIX + id;
    }

    private Snapshot load() {
        Map<String, WorkflowDefinition> definitions = new HashMap<>();
        Map<String, String> problems = new HashMap<>();
        Map<String, String> invalidKeys = new HashMap<>();
        Set<String> fromNewerVersion = new HashSet<>();
        Set<String> keys = new HashSet<>();
        for (String key : secrets.names()) {
            if (!key.startsWith(PREFIX)) continue;
            keys.add(key);
            String id = key.substring(PREFIX.length());
            try {
                String stored = secrets.secret(key).orElseThrow();
                if (WorkflowCodec.isFromNewerVersion(stored)) {
                    fromNewerVersion.add(id);
                } else {
                    definitions.put(id, decode(id, key, stored));
                }
            } catch (RuntimeException _) {
                problems.put(id, INVALID);
                invalidKeys.put(id, key);
            }
        }
        return new Snapshot(definitions, problems, invalidKeys, fromNewerVersion, keys);
    }

    private WorkflowDefinition decode(String id, String key, String stored) {
        if (!secretName(id).equals(key)) throw new IllegalArgumentException("Invalid key");
        WorkflowDefinition definition = codec.decode(stored);
        if (!definition.id().equals(id)) throw new IllegalArgumentException("ID mismatch");
        return definition;
    }

    private String newId(Set<String> keys) {
        byte[] bytes = new byte[6];
        for (int attempt = 0; attempt < ID_ATTEMPTS; attempt++) {
            random.nextBytes(bytes);
            StringBuilder id = new StringBuilder("w-");
            for (byte value : bytes) id.append(Character.forDigit((value >>> 4) & 15, 16))
                    .append(Character.forDigit(value & 15, 16));
            if (!keys.contains(secretName(id.toString()))) return id.toString();
        }
        throw new WorkflowException(WorkflowException.Stage.WORKFLOW, "could not allocate workflow ID");
    }

    private ReentrantLock stripe(String id) {
        if (id == null) throw new IllegalArgumentException("Unknown workflow");
        return stripes[Math.floorMod(id.hashCode(), stripes.length)];
    }

    private WorkflowDefinition currentDefinition(Snapshot current, String id, long revision) {
        WorkflowDefinition definition = current.definitions.get(id);
        if (definition == null || definition.revision() != revision) throw changedWorkflow();
        return definition;
    }

    private static long nextRevision(long revision) {
        if (revision == Long.MAX_VALUE) throw changedWorkflow();
        return revision + 1;
    }

    private static WorkflowException changedWorkflow() {
        return new WorkflowException(WorkflowException.Stage.WORKFLOW, CHANGED);
    }

    private void changed() {
        events.publishEvent(new WorkflowChangedEvent());
    }

    /** Only {@code workflowId}'s rail is loaded again: the other workflows keep their last good tiles. */
    private void changed(String workflowId) {
        events.publishEvent(new WorkflowChangedEvent(workflowId));
    }

    private record Snapshot(Map<String, WorkflowDefinition> definitions, Map<String, String> problems,
                            Map<String, String> invalidKeys, Set<String> fromNewerVersion, Set<String> keys) {
        Snapshot {
            definitions = Map.copyOf(definitions);
            problems = Map.copyOf(problems);
            invalidKeys = Map.copyOf(invalidKeys);
            fromNewerVersion = Set.copyOf(fromNewerVersion);
            keys = Set.copyOf(keys);
        }

        Snapshot withCreated(WorkflowDefinition definition) {
            Map<String, WorkflowDefinition> nextDefinitions = new HashMap<>(definitions);
            nextDefinitions.put(definition.id(), definition);
            Set<String> nextKeys = new HashSet<>(keys);
            nextKeys.add(secretName(definition.id()));
            return new Snapshot(nextDefinitions, problems, invalidKeys, fromNewerVersion, nextKeys);
        }

        Snapshot withUpdated(WorkflowDefinition definition) {
            Map<String, WorkflowDefinition> nextDefinitions = new HashMap<>(definitions);
            nextDefinitions.put(definition.id(), definition);
            return new Snapshot(nextDefinitions, problems, invalidKeys, fromNewerVersion, keys);
        }

        Snapshot without(String id, String key) {
            Map<String, WorkflowDefinition> nextDefinitions = new HashMap<>(definitions);
            Map<String, String> nextProblems = new HashMap<>(problems);
            Map<String, String> nextInvalidKeys = new HashMap<>(invalidKeys);
            Set<String> nextKeys = new HashSet<>(keys);
            nextDefinitions.remove(id);
            nextProblems.remove(id);
            nextInvalidKeys.remove(id);
            nextKeys.remove(key);
            return new Snapshot(nextDefinitions, nextProblems, nextInvalidKeys, fromNewerVersion, nextKeys);
        }
    }
}
