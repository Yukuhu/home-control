package dev.andre.homecontrol.themes;

import org.junit.jupiter.api.Test;

import java.io.IOException;

import static dev.andre.homecontrol.themes.ThemeTestPackages.read;
import static org.assertj.core.api.Assertions.assertThat;

class ThemeAssetTest {
    @Test void anAssetCannotBeChangedThroughTheArrayItWasMadeFrom() {
        byte[] input = {1, 2};
        ThemeAsset asset = ThemeAsset.inMemory("text/css", input);
        input[0] = 3;
        assertThat(read(asset)).containsExactly(1, 2);
        assertThat(asset.length()).isEqualTo(2);
    }

    @Test void eachOpenReadsTheWholeAssetAgain() throws IOException {
        ThemeAsset asset = ThemeAsset.inMemory("text/css", new byte[] {1, 2, 3});
        try (var first = asset.open()) {
            assertThat(first.read()).isEqualTo(1);
            assertThat(read(asset)).containsExactly(1, 2, 3);
            assertThat(first.readAllBytes()).containsExactly(2, 3);
        }
    }

    @Test void toStringNamesTheTypeAndLengthOnly() {
        assertThat(ThemeAsset.inMemory("text/css", new byte[] {1, 2}))
                .hasToString("ThemeAsset[contentType=text/css, length=2]");
    }
}
