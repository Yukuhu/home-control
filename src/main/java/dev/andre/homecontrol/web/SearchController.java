package dev.andre.homecontrol.web;

import dev.andre.homecontrol.content.SearchOutcome;
import dev.andre.homecontrol.content.SearchService;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.List;

/**
 * The dashboard's debounced search box (D5). Its results answer at once with a section per source, and each section
 * loads that source's results on its own, so a slow source holds up only its own section.
 */
@Controller
public class SearchController {

    private static final int LIMIT = 20;

    public record SearchHitsView(String sourceId, String sourceName, List<ContentItemView> items) {
    }

    public record SearchFailureView(String sourceId, String sourceName, String message) {
    }

    /** A source the search box asks as the user types: its section, until its results replace it. */
    public record SourceView(String sourceId, String sourceName) {
    }

    /** One source's answer in the search box: what it found, or why it found nothing. */
    public record SourceSectionView(String sourceId, String sourceName, List<ContentItemView> items, String message) {
        /** Found nothing, and failed at nothing: its section stays, hidden, so the page can tell all have answered. */
        public boolean empty() {
            return items.isEmpty() && message == null;
        }
    }

    /** A source left out of the unified search, offered as a button the user can press to search it too. */
    public record OnDemandView(String sourceId, String sourceName, String note) {
    }

    private final SearchService search;

    public SearchController(SearchService search) {
        this.search = search;
    }

    @GetMapping("/search/results")
    public String results(@RequestParam(required = false) String q, Model model) {
        String query = q == null ? "" : q.strip();
        model.addAttribute("query", query);

        String state = stateFor(query);
        if (state.equals("done")) {
            model.addAttribute("sources", search.asYouTypeSources().stream()
                    .map(source -> new SourceView(source.id(), source.displayName()))
                    .toList());
            model.addAttribute("onDemand", search.onDemandSources().stream()
                    .map(source -> new OnDemandView(source.id(), source.displayName(), source.searchNote().orElse(null)))
                    .toList());
        }
        model.addAttribute("state", state);
        return "fragments/search :: results";
    }

    /**
     * One source's section of {@link #results}, which it replaces: its results, its failure, or hidden when it found
     * nothing. Never an on-demand source: this is a GET, and an on-demand search spends that source's quota.
     */
    @GetMapping("/search/results/{sourceId}")
    public String sourceSection(@PathVariable String sourceId, @RequestParam(required = false) String q, Model model) {
        String query = q == null ? "" : q.strip();
        model.addAttribute("section", stateFor(query).equals("done") ? section(sourceId, query)
                : new SourceSectionView(sourceId, sourceId, List.of(), null));
        return "fragments/search :: source-section";
    }

    private SourceSectionView section(String sourceId, String query) {
        SearchOutcome outcome;
        try {
            outcome = search.searchAsYouType(sourceId, query, LIMIT);
        } catch (IllegalArgumentException e) {
            return new SourceSectionView(sourceId, sourceId, List.of(), e.getMessage());
        }
        if (!outcome.failures().isEmpty()) {
            SearchOutcome.Failure failure = outcome.failures().getFirst();
            return new SourceSectionView(sourceId, failure.source().displayName(), List.of(), failure.message());
        }
        String name = outcome.hits().stream().map(hit -> hit.source().displayName()).findFirst().orElse(sourceId);
        List<ContentItemView> items = outcome.hits().stream()
                .flatMap(hit -> hit.items().stream())
                .map(ContentItemView::of)
                .toList();
        return new SourceSectionView(sourceId, name, items, null);
    }

    /**
     * On demand only (a button press, never as-you-type): this spends the source's own quota
     * (e.g. a YouTube Data API search.list call), so it is a POST — CrossOriginFilter then refuses
     * a cross-site request before it can spend anything.
     */
    @PostMapping("/search/results/{sourceId}")
    public String sourceResults(@PathVariable String sourceId, @RequestParam(required = false) String q, Model model) {
        String query = q == null ? "" : q.strip();
        model.addAttribute("query", query);

        String state = stateFor(query);
        if (state.equals("done")) {
            try {
                Filled filled = fillResults(search.searchOnDemand(sourceId, query, LIMIT));
                model.addAttribute("hits", filled.hits());
                model.addAttribute("failures", filled.failures());
            } catch (IllegalArgumentException e) {
                model.addAttribute("sourceError", e.getMessage());
            }
        }
        model.addAttribute("state", state);
        return "fragments/search :: source-results";
    }

    private static String stateFor(String query) {
        if (query.isEmpty()) {
            return "empty";
        }
        if (query.length() < 2) {
            return "short";
        }
        if (query.length() > 100) {
            return "long";
        }
        return "done";
    }

    private record Filled(List<SearchHitsView> hits, List<SearchFailureView> failures) {
    }

    private static Filled fillResults(SearchOutcome outcome) {
        List<SearchHitsView> hits = outcome.hits().stream()
                .map(hit -> new SearchHitsView(hit.source().id(), hit.source().displayName(),
                        hit.items().stream().map(ContentItemView::of).toList()))
                .toList();
        List<SearchFailureView> failures = outcome.failures().stream()
                .map(failure -> new SearchFailureView(failure.source().id(), failure.source().displayName(), failure.message()))
                .toList();
        return new Filled(hits, failures);
    }
}
