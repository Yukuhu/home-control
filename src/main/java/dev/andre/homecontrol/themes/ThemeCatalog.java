package dev.andre.homecontrol.themes;

import dev.andre.homecontrol.config.Json;
import dev.andre.homecontrol.storage.DataDirectory;
import dev.andre.homecontrol.storage.StorageException;
import dev.andre.homecontrol.storage.VersionedJsonFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Validates immutable revisions before atomically publishing a versioned catalog snapshot.
 *
 * <p>Every page, key press and login check reads the catalog, so reads never wait: they see the {@link View} published
 * after the last change. Changes (install, remove) run one at a time under this object's monitor and publish a new
 * view once they are done; only then are the revisions that view no longer names removed from storage.
 *
 * <p>The catalog keeps descriptors, compiled CSS and an index of each revision's presentation files in memory. An
 * imported revision's images and fonts are read from its stored source when they are served, and an export reads that
 * source and checks it against its digest.
 *
 * <p>A failure the catalog carries on past (a theme it excludes, a revision it cannot remove, a catalog it cannot
 * write) is logged at WARN with its cause on one line, and with its stack at DEBUG. An upload it refuses is not: the
 * person who uploaded it sees why.
 */
public final class ThemeCatalog {
    private static final Logger log = LoggerFactory.getLogger(ThemeCatalog.class);
    /** Control, format and line-separator characters, which would start a new line in the log. */
    private static final Pattern NOT_ONE_LINE = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]");
    /** The longest cause a log line quotes: a package's text reaches a cause's message. */
    private static final int MAX_CAUSE_CHARS = 500;
    private static final int MAX_IMPORTS = 32;
    private static final long MAX_STORAGE = 256L * 1024 * 1024;
    private static final String THEMES_FIELD = "themes";
    private static final String TOKENS = "tokens.json";
    private static final String STYLESHEET = "theme.css";
    private static final String REVISION_PATTERN = "[a-f0-9]{64}";
    private static final String NOT_FOUND = "Theme was not found.";
    private static final String CHANGED_ON_DISK = "This theme's stored files have changed. Remove it and install it again.";
    private final Path directory;
    private final SourceWalk walk;
    private final ThemeTokens tokenSchema = new ThemeTokens();
    private final VersionedJsonFile<Map<String, Revision>> registry;
    private final Map<String, StoredTheme> builtins = new LinkedHashMap<>();
    private final Map<String, StoredTheme> installed = new LinkedHashMap<>();
    private final Map<String, StoredTheme> retained = new LinkedHashMap<>();
    private final Map<String, ThemeAsset> publicAssets = new HashMap<>();
    private final List<String> problems = new ArrayList<>();
    /** Revisions a change left unused, removed from storage once a view that no longer names them is published. */
    private final List<Unused> unused = new ArrayList<>();
    private Map<String, Revision> entries = Map.of();
    private boolean damagedRegistry;
    /** What readers see; replaced, never changed, by {@link #publishView()} under the monitor. */
    // An immutable record of copied collections, swapped whole: the volatile reference is all readers need.
    @SuppressWarnings("java:S3077")
    private volatile View view;

    /** One published state of the catalog, with each theme's descriptor worked out once. */
    private record View(Map<String, StoredTheme> stored, Map<String, ThemeDescriptor> descriptors,
                        List<ThemeDescriptor> themes, Map<String, ThemeAsset> publicAssets, List<String> problems) {
    }

    /**
     * Lists a revision's stored source as {@link Files#walk(Path, java.nio.file.FileVisitOption...)} does: a file that
     * goes or cannot be read while it is walked fails the stream with an {@link java.io.UncheckedIOException}.
     */
    @FunctionalInterface
    interface SourceWalk {
        java.util.stream.Stream<Path> paths(Path source) throws IOException;
    }

    public ThemeCatalog(DataDirectory data) {
        this(data, Files::walk);
    }

    /** With the walk a test makes fail part way, as a stored source that changes while it is read does. */
    ThemeCatalog(DataDirectory data, SourceWalk walk) {
        this.walk = walk;
        directory = data.resolve(DataDirectory.THEMES).toAbsolutePath().normalize();
        registry = new VersionedJsonFile<>(directory.resolve("catalog.json"), "the theme catalog", 1,
                Map::of, ThemeCatalog::readRegistry, ThemeCatalog::writeRegistry);
        for (String id : List.of("default", "cyberpunk")) {
            StoredTheme theme = bundled(id).bundled();
            builtins.put(id, theme);
            publicAssets.putAll(theme.presentation());
        }
        synchronized (this) {
            load();
            sweep();
            publishView();
        }
    }

    public List<ThemeDescriptor> themes() { return view.themes(); }

    public ThemeDescriptor require(String id) {
        ThemeDescriptor descriptor = view.descriptors().get(id);
        if (descriptor == null) throw new ThemeException(404, NOT_FOUND);
        return descriptor;
    }

    public ThemePackage inspect(byte[] bytes) { return validate(ThemeArchive.read(bytes), false); }
    public List<String> problems() { return view.problems(); }
    public String defaultColor() { return builtins.get("default").tokens().get("theme-color"); }
    public Optional<ThemeAsset> asset(String rawPath) { return Optional.ofNullable(view.publicAssets().get(rawPath)); }
    public byte[] export(String id) {
        StoredTheme theme = view.stored().get(id);
        if (theme == null) throw new ThemeException(404, NOT_FOUND);
        Map<String, byte[]> source = new LinkedHashMap<>(theme.builtIn() ? theme.bundledFiles() : storedSource(theme));
        // Export all additive token defaults while retaining original author CSS and relative asset paths.
        source.put(TOKENS, Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(new java.util.TreeMap<>(theme.tokens())));
        return ThemeArchive.write(source);
    }

    /** The stored source as it was validated: a file that changed is refused, a theme that is gone is not found. */
    private Map<String, byte[]> storedSource(StoredTheme theme) {
        try {
            Map<String, byte[]> files = readSource(theme.id(), theme.sourceRevision());
            if (ThemeArchive.sourceRevision(files).equals(theme.sourceRevision())) return files;
        } catch (NoSuchFileException e) {
            throw new ThemeException(404, NOT_FOUND, e);
        } catch (IOException | ThemeException e) {
            throw new ThemeException(409, CHANGED_ON_DISK, e);
        }
        throw new ThemeException(409, CHANGED_ON_DISK);
    }

    /** Unpacks and compiles the package before taking the monitor, so a second change waits only for the writes. */
    public ThemeDescriptor install(byte[] bytes, String expectedRevision) {
        ThemePackage candidate = inspect(bytes);
        synchronized (this) {
            try {
                return install(candidate, expectedRevision);
            } finally {
                publishAndReclaim();
            }
        }
    }

    /** The revision an update to {@code sourceRevision} stops retaining, whose files count as freed, or null. */
    private static String stopsRetaining(Revision previous, String sourceRevision) {
        if (previous == null || previous.previous() == null || previous.previous().equals(sourceRevision)) return null;
        return previous.previous();
    }

    /**
     * Under the monitor: refuses an install that would take the imported themes past {@link #MAX_STORAGE}, counting the
     * files of the revision it stops retaining as freed and a revision already on disk as taking nothing more.
     */
    private void checkStorage(String id, ThemePackage candidate, Path revisionPath, String replaced) throws IOException {
        long freed = replaced == null ? 0 : bytesUnder(revisionPath(id, replaced));
        long added = Files.exists(revisionPath, LinkOption.NOFOLLOW_LINKS) ? 0 : candidate.storedSize();
        if (bytesUnder(directory) - freed + added > MAX_STORAGE) {
            throw new ThemeException(507, "Imported theme storage exceeds the 256 MiB limit, including retained revisions.");
        }
    }

    /** Under the monitor. */
    private ThemeDescriptor install(ThemePackage candidate, String expectedRevision) {
        writable();
        String id = candidate.manifest().id();
        Revision previous = entries.get(id);
        StoredTheme prior = installed.get(id);
        String current = prior == null ? null : prior.revision();
        if (!Objects.equals(current, expectedRevision)) throw new ThemeException(409, "This theme changed after review. Review the current theme and try again.");
        if (candidate.revision().equals(current)) throw new ThemeException(409, "This theme package is already installed.");
        if (previous == null && entries.size() >= MAX_IMPORTS) throw new ThemeException(507, "The limit of 32 imported themes has been reached.");
        Path revisionPath = revisionPath(id, candidate.sourceRevision());
        String replaced = stopsRetaining(previous, candidate.sourceRevision());
        boolean published = false;
        try {
            checkStorage(id, candidate, revisionPath, replaced);
            published = publish(candidate);
            Map<String, Revision> next = new LinkedHashMap<>(entries);
            next.put(id, new Revision(candidate.sourceRevision(), previous == null ? null : previous.current()));
            registry.write(Map.copyOf(next)); // Durable commit point: mutate the in-memory view only after this succeeds.
            entries = Map.copyOf(next);
            // When publish found the revision on disk, it has read it back and checked that it is this source.
            StoredTheme stored = candidate.storedIn(revisionPath.resolve("source"));
            installed.put(id, stored);
            revoke(id);
            retained.remove(id);
            if (prior != null) { retained.put(id, prior); publicAssets.putAll(prior.presentation()); }
            publicAssets.putAll(stored.presentation());
            if (replaced != null) unused.add(new Unused(id, replaced));
            return stored.descriptor();
        } catch (IOException | StorageException e) {
            warn("Could not save theme " + id, e);
            if (published) reclaim(id, candidate.sourceRevision());
            throw unsaved("Could not save the theme. The previous catalog is unchanged", e);
        }
    }

    public synchronized void remove(String id) {
        try {
            removeInstalled(id);
        } finally {
            publishAndReclaim();
        }
    }

    /** Under the monitor, once a change ends, whether or not it succeeded. */
    private void publishAndReclaim() {
        publishView();
        // Only now does no view name these revisions; a request that looked one of their files up just before may
        // still miss it, as it would miss any file that is gone.
        if (reclaimUnused()) publishView(); // the revision that could not be removed shows on Appearance
    }

    /** Under the monitor. */
    private void removeInstalled(String id) {
        protect(id);
        writable();
        Revision old = entries.get(id);
        if (old == null) throw new ThemeException(404, NOT_FOUND);
        Map<String, Revision> next = new LinkedHashMap<>(entries);
        next.remove(id);
        try {
            registry.write(Map.copyOf(next));
        } catch (StorageException e) {
            warn("Could not remove theme " + id + " from the catalog", e);
            throw unsaved("Could not remove the theme. The catalog is unchanged", e);
        }
        entries = Map.copyOf(next);
        installed.remove(id);
        retained.remove(id);
        revoke(id);
        unused.add(new Unused(id, old.current()));
        if (old.previous() != null) unused.add(new Unused(id, old.previous()));
    }

    /** Under the monitor: what readers see from now on. */
    private void publishView() {
        Map<String, StoredTheme> stored = new LinkedHashMap<>(builtins);
        installed.values().stream().sorted(Comparator.comparing(StoredTheme::id)).forEach(theme -> stored.put(theme.id(), theme));
        Map<String, ThemeDescriptor> descriptors = new LinkedHashMap<>();
        stored.forEach((id, theme) -> descriptors.put(id, theme.descriptor()));
        view = new View(Map.copyOf(stored), Map.copyOf(descriptors), List.copyOf(descriptors.values()),
                Map.copyOf(publicAssets), List.copyOf(problems));
    }

    private ThemePackage validate(Map<String, byte[]> files, boolean builtin) {
        ThemeManifest manifest = ThemeArchive.manifest(files.get("theme.json"), builtin);
        Map<String, String> tokens = tokenSchema.read(files.get(TOKENS));
        Map<String, String> types = ThemeAssets.validate(files);
        String revision = ThemeArchive.revision(files);
        String css = ThemeArchive.utf8(files.getOrDefault(STYLESHEET, new byte[0]));
        if (css.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > ThemeArchive.MAX_CSS) throw ThemeException.tooLarge("Theme CSS exceeds 256 KiB.");
        String compiled = new ThemeCss(manifest.id(), revision, types).compile(tokens, css);
        return new ThemePackage(manifest, revision, tokens, files, compiled, types);
    }

    private ThemePackage bundled(String id) {
        Map<String, byte[]> files = new LinkedHashMap<>();
        String marker = "/themes/" + id + "/";
        var resolver = new org.springframework.core.io.support.PathMatchingResourcePatternResolver();
        try {
            for (var resource : resolver.getResources("classpath*:themes/" + id + "/**")) {
                String url = resource.getURL().toExternalForm();
                String name = url.substring(url.lastIndexOf(marker) + marker.length());
                if (name.isEmpty() || name.endsWith("/")) continue;
                ThemeArchive.path(name, false);
                try (var input = resource.getInputStream()) { files.put(name, input.readAllBytes()); }
            }
        } catch (IOException e) { throw new IllegalStateException("Cannot load bundled theme " + id, e); }
        return validate(files, true);
    }

    private void load() {
        try {
            if (Files.isSymbolicLink(directory) || Files.isSymbolicLink(registry.file())) throw new StorageException("Theme catalog cannot be a symbolic link.");
            entries = registry.read();
        } catch (StorageException e) {
            warn("Could not read the theme catalog " + registry.file(), e);
            damagedRegistry = true;
            problems.add("The theme catalog is unreadable or incompatible. It has been preserved; restore or repair /data/themes/catalog.json before changing themes.");
            return;
        }
        // One revision's files at a time: each package is garbage once the catalog keeps what it serves of it.
        entries.forEach((id, revision) -> {
            try {
                StoredTheme theme = readRevision(id, revision.current()).storedIn(sourcePath(id, revision.current()));
                installed.put(id, theme);
                publicAssets.putAll(theme.presentation());
            } catch (RuntimeException | IOException e) {
                warn("Imported theme " + id + " is excluded", e);
                problems.add("Imported theme '" + id + "' is damaged or incompatible and has been excluded.");
            }
            if (revision.previous() != null) {
                try {
                    StoredTheme previous = readRevision(id, revision.previous()).storedIn(sourcePath(id, revision.previous()));
                    retained.put(id, previous);
                    publicAssets.putAll(previous.presentation());
                }
                catch (RuntimeException | IOException e) {
                    warn("Revision " + revision.previous() + " of theme " + id + " is unavailable", e);
                    problems.add("A retained revision of theme '" + id + "' is unavailable.");
                }
            }
        });
    }

    /**
     * Under the monitor, at startup: removes what an install that stopped half way left behind. Staging directories
     * and temporary catalogs always go, since nothing names them. A revision directory goes only when catalog.json
     * exists and was read, and names it as neither the current nor the previous revision of its theme; a theme
     * directory that no entry names goes too once it is empty. Nothing else is touched, and no link is followed.
     */
    private void sweep() {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return;
        boolean catalogRead = !damagedRegistry && Files.isRegularFile(registry.file(), LinkOption.NOFOLLOW_LINKS);
        int removed = 0;
        for (Path file : contents(directory)) {
            String name = file.getFileName().toString();
            if (name.startsWith(".catalog.json-") && name.endsWith(".tmp") && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                    && removeLeftover(file)) {
                removed++;
            }
        }
        Path packages = packages();
        if (Files.isDirectory(packages, LinkOption.NOFOLLOW_LINKS)) {
            for (Path theme : contents(packages)) {
                String id = theme.getFileName().toString();
                if (ThemeArchive.validId(id) && !ThemeArchive.reserved(id) && Files.isDirectory(theme, LinkOption.NOFOLLOW_LINKS)) {
                    removed += sweep(theme, entries.get(id), catalogRead);
                }
            }
        }
        if (removed > 0) log.info("Removed unfinished theme installs and unused revisions: {}", removed);
    }

    /**
     * One theme's directory: its staging directories, and the revisions a catalog that was read does not name. Returns
     * how many it removed.
     */
    private int sweep(Path theme, Revision named, boolean catalogRead) {
        int removed = 0;
        for (Path child : contents(theme)) {
            String name = child.getFileName().toString();
            boolean unfinished = name.startsWith(".staging-");
            boolean unnamed = catalogRead && name.matches(REVISION_PATTERN)
                    && (named == null || !name.equals(named.current()) && !name.equals(named.previous()));
            if ((unfinished || unnamed) && Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS) && removeLeftover(child)) {
                removed++;
            }
        }
        if (catalogRead && named == null) {
            try {
                Files.deleteIfExists(theme);
            } catch (DirectoryNotEmptyException _) {
                // It holds files the sweep does not know, which stay.
            } catch (IOException e) {
                warn("Could not remove leftover theme storage " + theme, e);
            }
        }
        return removed;
    }

    /** Removes a leftover file or directory tree: true if it is gone. */
    private boolean removeLeftover(Path path) {
        try {
            if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) deleteTree(path);
            else Files.deleteIfExists(path);
            return true;
        } catch (IOException e) {
            warn("Could not remove leftover theme storage " + path, e);
            return false;
        }
    }

    /** A directory's entries, or none if it cannot be listed. */
    private static List<Path> contents(Path directory) {
        try (var paths = Files.list(directory)) {
            return paths.toList();
        } catch (IOException e) {
            warn("Could not list theme storage " + directory, e);
            return List.of();
        }
    }

    private ThemePackage readRevision(String id, String revision) throws IOException {
        Map<String, byte[]> files = readSource(id, revision);
        if (!files.keySet().containsAll(Set.of("theme.json", TOKENS, "LICENSE"))) throw ThemeException.invalid("Incomplete stored theme.");
        ThemePackage theme = validate(files, false);
        if (!theme.manifest().id().equals(id) || !theme.sourceRevision().equals(revision)) throw ThemeException.invalid("Stored theme revision does not match the catalog.");
        return theme;
    }

    /**
     * A stored revision's source files, if none is a link or out of place and they keep to the package limits. The walk
     * lists every path before any is read; each listed path's attributes are then read once, without following a link,
     * and a file's bytes after them. A path that is gone when the walk reaches it, when its attributes are read or when
     * its bytes are read throws {@link NoSuchFileException}, and one that cannot be read then throws its other
     * {@link IOException}. A file that went before the walk listed its directory is not among the files at all, and one
     * that changes, or is replaced by a link, between its attributes and its bytes being read is read as it then is
     * ({@link Files#readAllBytes} follows a link): only a check against the source digest finds those. One that changes
     * after its bytes were read is read as it was.
     */
    private Map<String, byte[]> readSource(String id, String revision) throws IOException {
        Path source = sourcePath(id, revision);
        noLinks(source);
        Map<String, byte[]> files = new LinkedHashMap<>();
        long total = 0;
        try (var paths = walk.paths(source)) {
            for (Path path : paths.toList()) {
                BasicFileAttributes stored = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (stored.isSymbolicLink()) throw ThemeException.invalid("Theme files cannot be symbolic links.");
                if (stored.isDirectory()) continue;
                if (!stored.isRegularFile()) throw ThemeException.invalid("Theme source is not a file.");
                String name = source.relativize(path).toString().replace(path.getFileSystem().getSeparator(), "/");
                ThemeArchive.path(name, false);
                total += stored.size();
                if (total > ThemeArchive.MAX_EXPANDED || files.size() >= ThemeArchive.MAX_ENTRIES) throw ThemeException.tooLarge("Stored theme exceeds package limits.");
                files.put(name, Files.readAllBytes(path));
            }
        } catch (java.io.UncheckedIOException e) {
            throw e.getCause(); // what the walk found, as a read would have thrown it
        }
        return files;
    }

    private boolean publish(ThemePackage theme) throws IOException {
        Path target = revisionPath(theme.manifest().id(), theme.sourceRevision());
        noLinks(target);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            readRevision(theme.manifest().id(), theme.sourceRevision());
            return false;
        }
        Files.createDirectories(target.getParent());
        Path staging = Files.createTempDirectory(target.getParent(), ".staging-");
        try {
            theme.writeTo(staging);
            Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
            return true;
        } finally { deleteTree(staging); }
    }

    private long bytesUnder(Path root) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return 0;
        noLinks(root);
        long total = 0;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.toList()) {
                if (Files.isSymbolicLink(path)) throw new IOException("Symbolic links are not valid theme storage.");
                if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) total += Files.size(path);
            }
        }
        return total;
    }

    private void writable() {
        if (damagedRegistry) throw new ThemeException(409, "The theme catalog is damaged or incompatible. Restore or repair it before changing themes.");
    }
    /** With what to do about it, as for every other write under /data. */
    private static ThemeException unsaved(String what, Exception cause) {
        return new ThemeException(507, StorageException.cannotWrite(what, cause, "check available storage and permissions").getMessage() + ".", cause);
    }
    private static void protect(String id) {
        if (ThemeArchive.reserved(id)) throw new ThemeException(409, "Built-in themes cannot be removed or replaced.");
    }
    private Path revisionPath(String id, String revision) {
        if (!ThemeArchive.validId(id) || ThemeArchive.reserved(id) || !revision.matches(REVISION_PATTERN)) {
            throw ThemeException.invalid("Invalid imported theme storage path.");
        }
        return packages().resolve(id).resolve(revision);
    }
    /** Where each imported theme keeps its revisions, as {@code packages/<id>/<source revision>/}. */
    private Path packages() { return directory.resolve("packages"); }
    private Path sourcePath(String id, String revision) { return revisionPath(id, revision).resolve("source"); }
    private void noLinks(Path path) throws IOException {
        Path part = directory;
        if (Files.isSymbolicLink(part)) throw new IOException("Theme storage is a symbolic link.");
        for (Path segment : directory.relativize(path)) {
            part = part.resolve(segment);
            if (Files.isSymbolicLink(part)) throw new IOException("Theme storage is a symbolic link.");
        }
    }
    private void revoke(String id) { publicAssets.keySet().removeIf(path -> path.startsWith("/themes/packages/" + id + "/")); }
    /** Removes a revision from storage; false, and a problem on Appearance, if it could not. */
    private boolean reclaim(String id, String revision) {
        try {
            deleteTree(revisionPath(id, revision));
            return true;
        } catch (IOException e) {
            warn("Could not remove unused revision " + revision + " of theme " + id, e);
            problems.add("An unused revision of theme '" + id + "' could not be reclaimed.");
            return false;
        }
    }
    /** Under the monitor, after a view that no longer names them is published: true if one could not be removed. */
    private boolean reclaimUnused() {
        boolean failed = false;
        for (Unused revision : unused) failed |= !reclaim(revision.id(), revision.revision());
        unused.clear();
        return failed;
    }
    private void deleteTree(Path root) throws IOException {
        Path packages = packages();
        Path normalized = root.toAbsolutePath().normalize();
        if (!normalized.startsWith(packages) || normalized.equals(packages)) {
            throw new IOException("Theme cleanup must stay inside package storage.");
        }
        noLinks(normalized);
        if (!Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) return;
        try (var paths = Files.walk(normalized)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }

    /** A failure the catalog carries on past: on one line at WARN, with its stack at DEBUG. */
    private static void warn(String failure, Exception cause) {
        if (log.isWarnEnabled()) log.warn("{}: {}", oneLine(failure), oneLine(causes(cause)));
        log.debug("{}", failure, cause);
    }

    /** The exception and its causes, each as its class and message, the way a stack trace heads them. */
    private static String causes(Throwable failure) {
        StringBuilder text = new StringBuilder(failure.toString());
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        seen.add(failure);
        for (Throwable cause = failure.getCause(); cause != null && seen.add(cause); cause = cause.getCause()) {
            text.append("; caused by ").append(cause);
        }
        return text.toString();
    }

    /**
     * On one line (control, format and line-separator characters become spaces), and cut short with "…". Unlike a
     * device's words, it is not redacted: a theme's failures name files under {@code /data/themes} and quote the
     * package's own text, and neither holds a secret the app keeps.
     */
    private static String oneLine(String text) {
        String flat = NOT_ONE_LINE.matcher(text).replaceAll(" ").strip();
        if (flat.length() <= MAX_CAUSE_CHARS) return flat;
        int end = MAX_CAUSE_CHARS - 1;
        if (Character.isHighSurrogate(flat.charAt(end - 1))) end--;
        return flat.substring(0, end) + "…";
    }

    private static Map<String, Revision> readRegistry(JsonNode document) {
        JsonNode themes = document.path(THEMES_FIELD);
        if (!themes.isObject()) throw new IllegalArgumentException("Theme catalog needs a themes object.");
        Map<String, Revision> entries = new LinkedHashMap<>();
        themes.properties().forEach(field -> {
            String id = field.getKey();
            if (!ThemeArchive.validId(id) || ThemeArchive.reserved(id)) throw new IllegalArgumentException("Invalid imported theme identity.");
            String current = field.getValue().path("current").asString("");
            JsonNode previousNode = field.getValue().path("previous");
            String previous = previousNode.isString() ? previousNode.asString() : null;
            if (!current.matches(REVISION_PATTERN) || (previous != null && !previous.matches(REVISION_PATTERN))) throw new IllegalArgumentException("Invalid imported theme revision.");
            entries.put(id, new Revision(current, previous));
        });
        if (entries.size() > MAX_IMPORTS) throw new IllegalArgumentException("Too many imported themes.");
        return Map.copyOf(entries);
    }
    private static ObjectNode writeRegistry(Map<String, Revision> entries) {
        ObjectNode document = Json.MAPPER.createObjectNode();
        ObjectNode themes = document.putObject(THEMES_FIELD);
        new java.util.TreeMap<>(entries).forEach((id, revision) -> {
            ObjectNode item = themes.putObject(id).put("current", revision.current());
            if (revision.previous() != null) item.put("previous", revision.previous());
        });
        return document;
    }
    private record Revision(String current, String previous) { }
    private record Unused(String id, String revision) { }
}
