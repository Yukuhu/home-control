package dev.andre.homecontrol.core;

/** What {@link CodePairing#submit} reports: the adapter translates its protocol's result into this. */
public sealed interface CodePairingOutcome {

    /**
     * The device accepted the secret; a credential now exists for it. {@code device} is as the registry has it.
     * {@code first} is false when the same code was sent again, as a double click does: this answer repeats the one
     * that made the pairing.
     */
    record Paired(Device device, boolean first) implements CodePairingOutcome {

        public Paired repeated() {
            return new Paired(device, false);
        }
    }

    /** The code did not match. The device will show a new one, so restart the flow. */
    record WrongCode() implements CodePairingOutcome {
    }

    /** Pairing could not proceed at all — a transport or protocol failure, not a wrong code. */
    record Failed(String reason) implements CodePairingOutcome {
    }
}
