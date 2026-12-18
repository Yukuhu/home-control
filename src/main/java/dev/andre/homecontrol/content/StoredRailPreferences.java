package dev.andre.homecontrol.content;

import dev.andre.homecontrol.core.content.ContentSource;
import dev.andre.homecontrol.core.content.ContentSources;
import dev.andre.homecontrol.core.content.RailDescriptor;
import dev.andre.homecontrol.core.content.SourcePreferences;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@link RailPreferences} backed by the stored {@link SourcePreferences} (spec D4): rail order,
 * hidden rails, disabled sources and per-source refresh intervals all come from here now.
 */
public class StoredRailPreferences implements RailPreferences {

    private final SourcePreferencesService preferences;
    private final ContentProperties properties;

    public StoredRailPreferences(SourcePreferencesService preferences, ContentProperties properties) {
        this.preferences = preferences;
        this.properties = properties;
    }

    @Override
    public List<RailDescriptor> rails(List<ContentSource> sources) {
        SourcePreferences current = preferences.current();
        return allRailsInOrder(sources, current).stream()
                .filter(descriptor -> !current.hiddenRails().contains(RailSnapshot.key(descriptor)))
                .toList();
    }

    /** Every rail of every available, enabled source, in display order — hidden rails included, for the setup page. */
    public List<RailDescriptor> allRailsInOrder(List<ContentSource> sources) {
        return allRailsInOrder(sources, preferences.current());
    }

    /**
     * Moves a rail one place up or down the order {@link #allRailsInOrder} gives, and saves that whole order. The move
     * is decided on the preferences as they are saved, inside {@link SourcePreferencesService#update}, so a move saved
     * meanwhile, from another tab, is kept. The sources are asked for their rails before, outside its lock. The first
     * rail moved up, or the last one down, stays where it is.
     *
     * @throws IllegalArgumentException when no available, enabled source offers the rail; nothing is saved then
     */
    public void moveRail(List<ContentSource> sources, String railKey, boolean up) {
        List<RailDescriptor> offered = offered(sources, Set.of());
        preferences.update(current -> {
            List<String> order = new ArrayList<>(inOrder(offered, current).stream().map(RailSnapshot::key).toList());
            int index = order.indexOf(railKey);
            if (index < 0) {
                throw new IllegalArgumentException("No rail " + railKey);
            }
            int other = up ? index - 1 : index + 1;
            if (other >= 0 && other < order.size()) {
                Collections.swap(order, index, other);
            }
            return current.withRailOrder(order);
        });
    }

    private static List<RailDescriptor> allRailsInOrder(List<ContentSource> sources, SourcePreferences current) {
        return inOrder(offered(sources, current.disabledSources()), current);
    }

    /** The rails of every available source but those switched off, in source order. Asks each source. */
    private static List<RailDescriptor> offered(List<ContentSource> sources, Set<String> switchedOff) {
        return sources.stream()
                .filter(ContentSources::available)
                .filter(source -> !switchedOff.contains(source.id()))
                .flatMap(source -> ContentSources.rails(source).stream())
                .toList();
    }

    /** The rails of the sources {@code current} leaves on: first in its stored order, then the rest as offered. */
    private static List<RailDescriptor> inOrder(List<RailDescriptor> offered, SourcePreferences current) {
        Map<String, RailDescriptor> remaining = new LinkedHashMap<>();
        offered.stream()
                .filter(descriptor -> !current.disabledSources().contains(descriptor.sourceId()))
                .forEach(descriptor -> remaining.put(RailSnapshot.key(descriptor), descriptor));

        List<RailDescriptor> ordered = new ArrayList<>();
        for (String key : current.railOrder()) {
            RailDescriptor descriptor = remaining.remove(key);
            if (descriptor != null) {
                ordered.add(descriptor);
            }
        }
        ordered.addAll(remaining.values());
        return ordered;
    }

    @Override
    public Duration refreshInterval(ContentSource source) {
        Integer minutes = preferences.current().refreshMinutes().get(source.id());
        return minutes != null ? Duration.ofMinutes(minutes) : defaultRefreshInterval(source);
    }

    /** What {@link #refreshInterval} would return with no stored override — the setup page's placeholder. */
    public Duration defaultRefreshInterval(ContentSource source) {
        Duration configured = properties.rails().refreshIntervals().get(source.id());
        return configured != null ? configured : source.defaultRefreshInterval();
    }

    @Override
    public boolean sourceEnabled(String sourceId) {
        return !preferences.current().disabledSources().contains(sourceId);
    }
}
