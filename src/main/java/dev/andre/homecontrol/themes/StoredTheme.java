package dev.andre.homecontrol.themes;

import java.util.Map;

/**
 * What the catalog keeps of a published revision: its descriptor, its tokens and an index of its presentation assets.
 * An imported revision's images and fonts stay in their files under {@code /data/themes}, and only its compiled CSS is
 * in memory. A built-in theme, which ships in the jar, is kept whole.
 */
final class StoredTheme {
    private final ThemeDescriptor descriptor;
    private final String sourceRevision;
    private final Map<String, String> tokens;
    private final Map<String, ThemeAsset> presentation;
    /** A built-in theme's package, which an export copies; null for an imported theme. */
    private final ThemePackage bundled;

    StoredTheme(ThemeDescriptor descriptor, String sourceRevision, Map<String, String> tokens,
                Map<String, ThemeAsset> presentation, ThemePackage bundled) {
        this.descriptor = descriptor;
        this.sourceRevision = sourceRevision;
        this.tokens = Map.copyOf(tokens);
        this.presentation = Map.copyOf(presentation);
        this.bundled = bundled;
    }

    ThemeDescriptor descriptor() { return descriptor; }
    String id() { return descriptor.id(); }
    String revision() { return descriptor.revision(); }
    String sourceRevision() { return sourceRevision; }
    boolean builtIn() { return descriptor.builtIn(); }
    Map<String, String> tokens() { return tokens; }
    Map<String, ThemeAsset> presentation() { return presentation; }

    /** A copy of a built-in theme's files. An imported theme's are in its storage, which an export reads. */
    Map<String, byte[]> bundledFiles() {
        if (bundled == null) throw new IllegalStateException("Theme " + id() + " is not built in.");
        return bundled.files();
    }
}
