package dev.andre.homecontrol.adapters.mac.protocol;

/**
 * A request from the Mac ({@code requests.v1}): each carries the id its one answer repeats. Its source, item and row
 * follow protocol v1's rules; {@code toString} names neither the item nor the row's contents.
 */
public sealed interface MacRequest {

    long id();

    String source();

    /** Plays a tile Home Control pushed, from its resume point or the start. */
    record Play(long id, String source, String item, boolean fromStart) implements MacRequest {
        @Override
        public String toString() {
            return "Play[id=" + id + ", source=" + source + (fromStart ? ", from the start" : "") + "]";
        }
    }

    /** Asks how Home Control would play a tile it pushed, without playing it. */
    record Preview(long id, String source, String item) implements MacRequest {
        @Override
        public String toString() {
            return "Preview[id=" + id + ", source=" + source + "]";
        }
    }

    /** Loads one of Home Control's rows again; {@code rail} is the row's key. */
    record Refresh(long id, String source, String rail) implements MacRequest {
    }
}
