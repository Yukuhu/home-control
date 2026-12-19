package dev.andre.homecontrol.themes;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;

import static dev.andre.homecontrol.themes.ThemeTestPackages.read;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ThemeAssetTest {
    @TempDir Path directory;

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

    @Test void aStoredAssetIsReadFromItsFileEachTime() throws IOException {
        Path file = Files.write(directory.resolve("font.woff2"), new byte[] {1, 2});
        ThemeAsset asset = ThemeAsset.stored("font/woff2", file, 2);
        assertThat(read(asset)).containsExactly(1, 2);
        Files.write(file, new byte[] {3, 4});
        assertThat(read(asset)).containsExactly(3, 4);
        assertThat(asset).hasToString("ThemeAsset[contentType=font/woff2, length=2]");
    }

    @Test void aStoredAssetDoesNotFollowASymbolicLink() throws IOException {
        Path elsewhere = Files.write(directory.resolve("elsewhere.woff2"), new byte[] {1, 2});
        Path link = Files.createSymbolicLink(directory.resolve("font.woff2"), elsewhere);
        ThemeAsset asset = ThemeAsset.stored("font/woff2", link, 2);
        assertThatThrownBy(asset::open).isInstanceOf(ThemeAsset.Unreadable.class)
                .hasMessage(link + " could not be read")
                .cause().hasMessageContaining("symbolic link");
    }

    @Test void aStoredAssetWhoseFileIsGoneIsUnreadable() {
        Path gone = directory.resolve("font.woff2");
        ThemeAsset asset = ThemeAsset.stored("font/woff2", gone, 2);
        assertThatThrownBy(asset::open).isInstanceOf(ThemeAsset.Unreadable.class)
                .cause().isInstanceOf(NoSuchFileException.class);
    }

    @Test void aStoredAssetWhoseFileChangedLengthIsUnreadable() throws IOException {
        // A response has already said the checked length; a file of another length would end it short or overrun it.
        Path file = Files.write(directory.resolve("font.woff2"), new byte[] {1, 2, 3});
        ThemeAsset asset = ThemeAsset.stored("font/woff2", file, 2);
        assertThatThrownBy(asset::open).isInstanceOf(ThemeAsset.Unreadable.class)
                .cause().hasMessage("it is 3 bytes long, not the 2 that were checked");
    }

    @Test void aStoredAssetWhoseFileFailsToReadIsUnreadable() throws IOException {
        // A directory of the checked length opens, as a file that a failing card cannot read does, and then fails.
        Path notAFile = Files.createDirectory(directory.resolve("font.woff2"));
        ThemeAsset asset = ThemeAsset.stored("font/woff2", notAFile, Files.size(notAFile));
        try (InputStream input = asset.open()) {
            assertThatThrownBy(input::readAllBytes).isInstanceOf(ThemeAsset.Unreadable.class)
                    .hasMessage(notAFile + " could not be read");
            assertThatThrownBy(input::read).isInstanceOf(ThemeAsset.Unreadable.class);
            // Spring sends a whole asset with transferTo.
            assertThatThrownBy(() -> input.transferTo(OutputStream.nullOutputStream()))
                    .isInstanceOf(ThemeAsset.Unreadable.class);
        }
    }
}
