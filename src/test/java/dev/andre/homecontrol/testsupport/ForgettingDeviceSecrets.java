package dev.andre.homecontrol.testsupport;

import dev.andre.homecontrol.core.DeviceEnrollment;
import dev.andre.homecontrol.core.DeviceSecrets;

import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;

/**
 * {@link DeviceSecrets} in memory that forget a device the moment the next key is stored, as Forget pressed on Setup
 * while a pairing saves its key. The forget runs on a thread of its own, and the store returns once that forget has
 * ended or waits for a lock, such as the registry lock the store may be holding: then it ends after the store's caller
 * lets go of the lock.
 */
public final class ForgettingDeviceSecrets implements DeviceSecrets {

    private static final Duration PATIENCE = Duration.ofSeconds(5);

    private final InMemoryDeviceSecrets stored = new InMemoryDeviceSecrets();
    private final AtomicReference<Runnable> forgetOnStore = new AtomicReference<>();
    private volatile Thread forgetting;

    /** The next key stored has {@code enrollment} forget the device {@code id} meanwhile. */
    public void forgetOnNextStore(DeviceEnrollment enrollment, String id) {
        forgetOnStore.set(() -> enrollment.forget(id));
    }

    @Override
    public Optional<String> deviceSecret(String name) {
        return stored.deviceSecret(name);
    }

    @Override
    public void putDeviceSecret(String name, String value) {
        stored.putDeviceSecret(name, value);
        Runnable forget = forgetOnStore.getAndSet(null);
        if (forget != null) {
            Thread thread = Thread.ofPlatform().name("forgetting").start(forget);
            forgetting = thread;
            await().atMost(PATIENCE)
                    .until(() -> !thread.isAlive() || thread.getState() == Thread.State.BLOCKED);
        }
    }

    @Override
    public void removeDeviceSecrets(Collection<String> names) {
        stored.removeDeviceSecrets(names);
    }

    @Override
    public Set<String> deviceSecretNames() {
        return stored.deviceSecretNames();
    }

    /** Everything stored, by name. */
    public Map<String, String> all() {
        return stored.all();
    }

    /** Waits for the forget a store started to end, and says whether it did. */
    public boolean forgotten() throws InterruptedException {
        Thread thread = forgetting;
        if (thread == null) {
            return false;
        }
        return thread.join(PATIENCE);
    }
}
