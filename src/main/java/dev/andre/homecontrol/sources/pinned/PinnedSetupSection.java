package dev.andre.homecontrol.sources.pinned;

import dev.andre.homecontrol.config.ConditionalOnModule;
import dev.andre.homecontrol.config.Module;
import dev.andre.homecontrol.config.SetupSection;
import dev.andre.homecontrol.core.RedactedUris;
import dev.andre.homecontrol.core.playback.ServiceLinks;
import java.net.URI;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnModule(Module.PINNED)
public class PinnedSetupSection extends SetupSection {

    /**
     * {@code url} names the link to a person; it is not always the whole link. {@code name} is what the pin's buttons
     * call it, which tells it from the other pins.
     */
    public record PinView(String id, String title, String subtitle, String url, String name, boolean first,
                          boolean last) {
    }

    /** What the setup page shows about pinned shortcuts; {@code problem} is why the pins cannot be read, or null. */
    public record View(List<PinView> pins, int maxPins, String problem) {
    }

    private final ObjectProvider<PinnedShortcuts> shortcuts;
    private final ObjectProvider<PinnedProperties> properties;

    public PinnedSetupSection(ObjectProvider<PinnedShortcuts> shortcuts, ObjectProvider<PinnedProperties> properties) {
        super("pinned", "Pinned links", Group.CONTENT_SOURCES, 40);
        this.shortcuts = shortcuts;
        this.properties = properties;
    }

    @Override
    public View view(URI baseUrl) {
        PinnedShortcuts service = shortcuts.getIfAvailable();
        PinnedProperties props = properties.getIfAvailable();
        if (service == null || props == null) {
            return null;
        }
        List<Pin> all = service.all();
        List<PinView> views = new java.util.ArrayList<>();
        for (int i = 0; i < all.size(); i++) {
            Pin pin = all.get(i);
            views.add(new PinView(pin.id(), pin.title(), pin.subtitle(), shown(pin), name(all, i),
                    i == 0, i == all.size() - 1));
        }
        return new View(List.copyOf(views), props.maxPins(), service.problem().orElse(null));
    }

    /**
     * The title, with the link when another pin has that title too, as pins without a title of their own do, and with
     * the place in the list when that pin's link looks the same.
     */
    private static String name(List<Pin> all, int index) {
        Pin pin = all.get(index);
        List<Pin> namesakes = all.stream().filter(other -> other.title().equals(pin.title())).toList();
        if (namesakes.size() == 1) {
            return pin.title();
        }
        String url = shown(pin);
        String name = pin.title() + " · " + url;
        return namesakes.stream().filter(other -> shown(other).equals(url)).count() == 1
                ? name : name + " · number " + (index + 1);
    }

    /**
     * A streaming service's link names its title in the query, so it is shown whole. The query and the user info of any
     * other link can hold a key or a password, as one copied from a media server does, and stay on the server.
     */
    private static String shown(Pin pin) {
        return ServiceLinks.displayName(pin.service()).isPresent()
                ? pin.url().toString() : RedactedUris.withoutQuery(pin.url());
    }
}
