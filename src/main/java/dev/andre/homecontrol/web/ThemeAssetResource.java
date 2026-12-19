package dev.andre.homecontrol.web;

import dev.andre.homecontrol.themes.ThemeAsset;
import org.springframework.core.io.AbstractResource;

import java.io.IOException;
import java.io.InputStream;

/**
 * A theme asset as Spring sends a file: read when the response is written, never copied, and with a known length, so
 * that the response says it and can answer a {@code Range} (an {@code InputStreamResource} answers that with 416).
 */
final class ThemeAssetResource extends AbstractResource {

    private final ThemeAsset asset;

    ThemeAssetResource(ThemeAsset asset) {
        this.asset = asset;
    }

    /**
     * Throws {@link ThemeAsset.Unreadable} if a stored asset's file cannot be opened, and its stream does if the file
     * fails to read, so that a failure of the file is not taken for one of the response.
     */
    @Override
    public InputStream getInputStream() throws IOException {
        return asset.open();
    }

    @Override
    public long contentLength() {
        return asset.length();
    }

    @Override
    public boolean exists() {
        return true;
    }

    @Override
    public String getDescription() {
        return asset.toString();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ThemeAssetResource resource && resource.asset.equals(asset);
    }

    @Override
    public int hashCode() {
        return asset.hashCode();
    }
}
