package dev.andre.homecontrol.device;

import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceHandle;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceState;
import dev.andre.homecontrol.storage.StorageException;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RegistryWorkTest {

    /** One step of an operation, and whether it ran while holding the registry lock. */
    private record Ran(String step, boolean underTheLock) {
    }

    private final RegistryLock lock = new RegistryLock();
    private final List<Ran> ran = new CopyOnWriteArrayList<>();
    private final StubAdapter tv = new StubAdapter("tv", DeviceKind.ANDROID_TV, false, false) {
        @Override
        public DeviceHandle connect(Device device, Consumer<DeviceState> onChange) {
            note("connect " + device.id());
            return super.connect(device, onChange);
        }

        @Override
        public void afterForget(Device device) {
            note("afterForget " + device.id());
        }
    };
    private final DeviceConnections connections = new DeviceConnections(Map.of("tv", tv), event -> {
    }, (id, adapterId, updates, current) -> {
    });
    private final RegistryWork work = new RegistryWork(lock, connections,
            event -> note(event.getClass().getSimpleName()));

    private void note(String step) {
        ran.add(new Ran(step, Thread.holdsLock(lock)));
    }

    private static Device device(String id) {
        return new Device(id, id, DeviceKind.ANDROID_TV, "10.0.0.5", Map.of("tv", Map.of()), Instant.EPOCH);
    }

    @Test
    void anOperationDecidesUnderTheLockThenConnectsPublishesAndFinishesForgettingAfterIt() {
        Device kept = device("kept");

        Device decided = work.call(after -> {
            note("decide");
            after.connect(kept);
            after.forget("gone");
            after.finishForgetting(tv, device("gone"));
            return kept;
        });

        assertThat(decided).isSameAs(kept);
        assertThat(ran).containsExactly(new Ran("decide", true), new Ran("connect kept", false),
                new Ran("DeviceStateChangedEvent", false), new Ran("DeviceForgottenEvent", false),
                new Ran("afterForget gone", false));
    }

    /** Fills {@code after} as a merge would, then fails to save, as a full disk would make it. */
    private Device fillThenFailToSave(AfterLock after) {
        after.connect(device("kept"));
        after.forget("gone");
        after.finishForgetting(tv, device("gone"));
        throw new StorageException("No space left on device");
    }

    @Test
    void anOperationThatFailsUnderTheLockConnectsPublishesAndFinishesNothing() {
        assertThatThrownBy(() -> work.run(this::fillThenFailToSave)).isInstanceOf(StorageException.class);
        assertThat(ran).isEmpty();
    }

    @Test
    void anOperationWithAResultThatFailsUnderTheLockConnectsPublishesAndFinishesNothing() {
        assertThatThrownBy(() -> work.call(this::fillThenFailToSave)).isInstanceOf(StorageException.class);
        assertThat(ran).isEmpty();
    }
}
