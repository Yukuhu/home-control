package dev.andre.homecontrol.content;

import dev.andre.homecontrol.core.content.ContentSource;
import dev.andre.homecontrol.core.content.ContentSourceException;
import dev.andre.homecontrol.core.content.ContentSources;
import dev.andre.homecontrol.core.playback.ContentItem;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;

/**
 * The search box (spec §6.1 search), one source at a time: each source answers under a deadline of its own, so a
 * slow one holds up only its own results, never another source's.
 */
public class SearchService {

    private static final String TIMEOUT_MESSAGE = " did not answer in time";

    private static final Logger log = LoggerFactory.getLogger(SearchService.class);

    private final ContentSources sources;
    private final RailPreferences preferences;
    private final ContentProperties properties;
    private final ExecutorService executor;

    public SearchService(ContentSources sources, RailPreferences preferences, ContentProperties properties,
                         ExecutorService executor) {
        this.sources = sources;
        this.preferences = preferences;
        this.properties = properties;
        this.executor = executor;
    }

    /** Searchable, available, enabled sources the search box asks as the user types, in source order. */
    public List<ContentSource> asYouTypeSources() {
        return sources.searchable().stream()
                .filter(source -> !source.searchOnDemand() && preferences.sourceEnabled(source.id()))
                .toList();
    }

    /**
     * One of {@link #asYouTypeSources()}, under the search box's deadline. Any other source is refused: a source
     * searched on demand spends a budget, which typing must never do.
     */
    public SearchOutcome searchAsYouType(String sourceId, String query, int limit) {
        ContentSource source = find(sourceId, candidate -> !candidate.searchOnDemand());
        return search(source, query, limit, properties.search().timeout());
    }

    /**
     * Runs one source's search on demand, e.g. after the user presses "Search YouTube", under the source's own
     * {@linkplain ContentSource#searchDeadline() deadline} where that is longer than the search box's: giving up on a
     * search that is already paid for would throw its answer away.
     */
    public SearchOutcome searchOnDemand(String sourceId, String query, int limit) {
        ContentSource source = find(sourceId, candidate -> true);
        Duration timeout = properties.search().timeout();
        Duration deadline = source.searchDeadline().filter(own -> own.compareTo(timeout) > 0).orElse(timeout);
        return search(source, query, limit, deadline);
    }

    /** Searchable, available, enabled sources that are left out of the search box and offered on demand. */
    public List<ContentSource> onDemandSources() {
        return sources.searchable().stream()
                .filter(source -> source.searchOnDemand() && preferences.sourceEnabled(source.id()))
                .toList();
    }

    private ContentSource find(String sourceId, Predicate<ContentSource> eligible) {
        return sources.searchable().stream()
                .filter(candidate -> candidate.id().equals(sourceId) && preferences.sourceEnabled(sourceId)
                        && eligible.test(candidate))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("No searchable source " + sourceId));
    }

    private SearchOutcome search(ContentSource source, String query, int limit, Duration deadline) {
        Future<List<ContentItem>> future = executor.submit(() -> source.search(query, limit));
        try {
            List<ContentItem> items = future.get(deadline.toNanos(), TimeUnit.NANOSECONDS);
            return new SearchOutcome(query, List.of(new SearchOutcome.Hits(source, items)), List.of());
        } catch (TimeoutException _) {
            future.cancel(true);
            return failed(query, source, source.displayName() + TIMEOUT_MESSAGE);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof ContentSourceException cause) {
                return failed(query, source, cause.getMessage());
            }
            log.warn("{} search failed", source.id(), e.getCause());
            return failed(query, source, source.displayName() + " could not search");
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            return failed(query, source, source.displayName() + TIMEOUT_MESSAGE);
        }
    }

    private static SearchOutcome failed(String query, ContentSource source, String message) {
        return new SearchOutcome(query, List.of(), List.of(new SearchOutcome.Failure(source, message)));
    }

    /** Releases the executor backing this service. */
    public void close() {
        executor.close();
    }
}
