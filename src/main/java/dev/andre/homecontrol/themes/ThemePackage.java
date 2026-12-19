package dev.andre.homecontrol.themes;

import dev.andre.homecontrol.storage.AtomicFiles;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * An immutable validation result: the source files, the compiled CSS and the types of the presentation assets. It
 * lives while a request reviews or installs it, or while the catalog checks one stored revision; the catalog keeps a
 * {@link StoredTheme} of it.
 */
public final class ThemePackage {
    private static final String STYLESHEET = "theme.css";
    private final ThemeManifest manifest;
    private final String revision;
    private final String sourceRevision;
    private final Map<String, String> tokens;
    private final Map<String, byte[]> files;
    private final byte[] compiled;
    private final Map<String, String> contentTypes;

    /**
     * Keeps the arrays of {@code files} without copying them: its callers in this package ({@code ThemeArchive.read},
     * and the catalog's reads of a stored revision and of a bundled theme) hand over arrays nothing else holds.
     */
    ThemePackage(ThemeManifest manifest, String revision, Map<String, String> tokens, Map<String, byte[]> files,
                 String compiled, Map<String, String> contentTypes) {
        this.manifest = manifest;
        this.revision = revision;
        this.sourceRevision = ThemeArchive.sourceRevision(files);
        this.tokens = Map.copyOf(tokens);
        this.files = Collections.unmodifiableMap(new LinkedHashMap<>(files));
        this.compiled = compiled.getBytes(StandardCharsets.UTF_8);
        this.contentTypes = Map.copyOf(contentTypes);
    }

    public ThemeManifest manifest() { return manifest; }
    public String revision() { return revision; }
    String sourceRevision() { return sourceRevision; }
    public Map<String, String> tokens() { return tokens; }

    /** A copy of every source file. */
    public Map<String, byte[]> files() {
        Map<String, byte[]> copy = new LinkedHashMap<>();
        files.forEach((name, bytes) -> copy.put(name, bytes.clone()));
        return Collections.unmodifiableMap(copy);
    }

    /** A copy of one source file, if the package has it. */
    public Optional<byte[]> file(String name) { return Optional.ofNullable(files.get(name)).map(byte[]::clone); }

    long storedSize() { return files.values().stream().mapToLong(b -> b.length).sum() + compiled.length; }
    String prefix() { return "/themes/packages/" + manifest.id() + "/" + revision + "/"; }

    /** Writes the revision as the catalog stores it: the source under {@code source/}, beside the compiled CSS. */
    void writeTo(Path directory) throws IOException {
        for (var file : files.entrySet()) AtomicFiles.write(directory.resolve("source").resolve(file.getKey()), file.getValue(), false);
        AtomicFiles.write(directory.resolve(STYLESHEET), compiled, false);
    }

    public ThemeDescriptor descriptor(boolean builtIn) {
        var assets = Stream.concat(Stream.of(STYLESHEET), contentTypes.keySet().stream()).map(name -> prefix() + name).sorted().toList();
        return new ThemeDescriptor(manifest.id(), manifest.name(), manifest.version(), manifest.author(),
                manifest.description(), manifest.license(), builtIn, revision, prefix() + STYLESHEET,
                files.containsKey("preview.png") ? prefix() + "preview.png" : null, tokens.get("theme-color"), assets);
    }

    /** A built-in theme as the catalog keeps it: every asset in memory, and its files for an export. */
    StoredTheme bundled() {
        Map<String, ThemeAsset> assets = stylesheet();
        contentTypes.forEach((name, type) -> assets.put(prefix() + name, ThemeAsset.inMemory(type, files.get(name))));
        return new StoredTheme(descriptor(true), sourceRevision, tokens, assets, this);
    }

    /**
     * An imported revision as the catalog keeps it: the compiled CSS in memory, and every other asset read from its
     * file under {@code source}, which holds the files this package was read from or written as.
     */
    StoredTheme storedIn(Path source) {
        Map<String, ThemeAsset> assets = stylesheet();
        contentTypes.forEach((name, type) -> assets.put(prefix() + name,
                ThemeAsset.stored(type, source.resolve(name), files.get(name).length)));
        return new StoredTheme(descriptor(false), sourceRevision, tokens, assets, null);
    }

    private Map<String, ThemeAsset> stylesheet() {
        Map<String, ThemeAsset> assets = new LinkedHashMap<>();
        assets.put(prefix() + STYLESHEET, ThemeAsset.inMemory("text/css", compiled));
        return assets;
    }
}
