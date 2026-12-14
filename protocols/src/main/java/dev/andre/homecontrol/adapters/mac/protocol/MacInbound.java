package dev.andre.homecontrol.adapters.mac.protocol;

/** A frame from the Mac, as {@link MacMessages#parse} reads it. */
sealed interface MacInbound {

    record PairPrompt(String name) implements MacInbound {
    }

    record PairedMessage(Paired paired) implements MacInbound {
    }

    record Rejected(String reasonCode, String reason) implements MacInbound {
    }

    record WelcomeMessage(Welcome welcome) implements MacInbound {
    }

    record StateMessage(MacState state) implements MacInbound {
    }

    record Pong(long id) implements MacInbound {
    }

    record RequestMessage(MacRequest request) implements MacInbound {
    }

    record QuickConnectMessage(MacQuickConnect request) implements MacInbound {
    }

    record JellyfinClientMessage(MacJellyfinClient client) implements MacInbound {
    }

    /** Anything unreadable or unknown, e.g. from a newer Mac. {@code why} never holds frame content. */
    record Ignored(String why) implements MacInbound {
    }
}
