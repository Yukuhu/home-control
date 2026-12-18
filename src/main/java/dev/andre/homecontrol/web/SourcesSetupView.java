package dev.andre.homecontrol.web;

import java.util.List;

/**
 * What the setup page's "Content sources" section shows (spec D4). {@code problem} is why the stored preferences cannot
 * be read, or null; the section then shows it in place of its forms, and the rest of the page still works.
 */
public record SourcesSetupView(List<SourceRow> sources, List<RailRow> rails, String locale, String region,
                               List<ProviderRow> providers, String problem) {

    static SourcesSetupView unreadable(String problem) {
        return new SourcesSetupView(List.of(), List.of(), null, null, List.of(), problem);
    }

    /** {@code refreshMinutes} is the stored override, or {@code null} to show {@code defaultMinutes} as a hint. */
    public record SourceRow(String id, String name, boolean available, boolean enabled, boolean searchable,
                            Integer refreshMinutes, long defaultMinutes) {
    }

    public record RailRow(String key, String title, String sourceName, boolean visible, boolean first, boolean last) {
    }

    public record ProviderRow(String key, String name, boolean selected) {
    }
}
