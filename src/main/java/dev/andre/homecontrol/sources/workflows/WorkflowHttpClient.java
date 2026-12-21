package dev.andre.homecontrol.sources.workflows;

import dev.andre.homecontrol.sources.http.GuardedHttpClient;
import dev.andre.homecontrol.sources.http.HttpUrls;
import dev.andre.homecontrol.sources.http.OutboundAddressPolicy;
import dev.andre.homecontrol.sources.http.OutboundRequest;
import dev.andre.homecontrol.sources.http.OutboundResponse;

import java.net.URI;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static dev.andre.homecontrol.sources.workflows.WorkflowException.Stage;

/** A workflow's GETs, same-origin redirects only, through a guarded client: one deadline, one slot, one body cap. */
public final class WorkflowHttpClient implements AutoCloseable {

    static final HttpUrls.Rules CALL_URLS = new HttpUrls.Rules(true, false, true, false, 8_192);
    private static final Set<String> DENIED_HEADERS = Set.of("host", "cookie", "connection", "content-length",
            "transfer-encoding", "te", "trailer", "upgrade", "keep-alive", "expect", "accept-encoding", "proxy");

    /** Whose slots a request takes, and what it does when they are all taken. */
    public enum Slots {
        /** Refreshes and Tests share these, and wait for a free one until their run must end. */
        SHARED,
        /** Plays have slots of their own, so nothing in the background holds one up; without a free one it fails at once. */
        PLAY
    }

    private final GuardedHttpClient shared;
    private final GuardedHttpClient plays;

    public WorkflowHttpClient(WorkflowProperties properties, OutboundAddressPolicy policy) {
        shared = guarded(properties, policy, properties.maxConcurrentFetches());
        plays = guarded(properties, policy, properties.maxConcurrentPlayFetches());
    }

    private static GuardedHttpClient guarded(WorkflowProperties properties, OutboundAddressPolicy policy, int slots) {
        return new GuardedHttpClient(new GuardedHttpClient.Profile("the workflow source",
                GuardedHttpClient.Redirects.SAME_ORIGIN, properties.maxRedirects(), properties.maxBytes(),
                properties.connectTimeout(), properties.requestTimeout(), slots, CALL_URLS),
                policy, failure -> new WorkflowException(Stage.FETCH, failure.reason()));
    }

    /** One GET with its URL and header values already expanded. Printing it shows neither. */
    public record Request(String url, List<WorkflowDraft.Header> headers) {
        public Request {
            headers = headers == null ? null : Collections.unmodifiableList(new java.util.ArrayList<>(headers));
        }

        @Override public String toString() { return "Request"; }
    }

    /** Fails at once with "busy" when every shared slot is taken. */
    public byte[] fetch(Request request) {
        return fetch(shared, outbound(request).failingFastWhenBusy());
    }

    /** Takes one of {@code slots}; the fetch ends at the deadline or the request timeout. */
    public byte[] fetch(Request request, Slots slots, long deadline) {
        return fetch(client(slots), admitted(outbound(request), slots, deadline));
    }

    public void checkMedia(URI uri) {
        checkMedia(shared, OutboundRequest.get(parse(uri, Stage.BUILD)).failingFastWhenBusy());
    }

    public void checkMedia(URI uri, Slots slots, long deadline) {
        checkMedia(client(slots), admitted(OutboundRequest.get(parse(uri, Stage.BUILD)), slots, deadline));
    }

    private GuardedHttpClient client(Slots slots) {
        return slots == Slots.PLAY ? plays : shared;
    }

    private static OutboundRequest admitted(OutboundRequest request, Slots slots, long deadline) {
        OutboundRequest ending = request.endingBy(deadline);
        return slots == Slots.PLAY ? ending.failingFastWhenBusy() : ending;
    }

    private static void checkMedia(GuardedHttpClient http, OutboundRequest request) {
        try {
            http.vet(request);
        } catch (WorkflowException failure) {
            throw new WorkflowException(Stage.BUILD, failure.detail());
        }
    }

    private static byte[] fetch(GuardedHttpClient http, OutboundRequest request) {
        OutboundResponse response = http.send(request);
        if (response.status() != 200) {
            throw new WorkflowException(Stage.FETCH, "server returned HTTP " + response.status());
        }
        return response.body();
    }

    private static OutboundRequest outbound(Request fetch) {
        if (fetch == null || fetch.headers() == null || fetch.headers().size() > 16) {
            throw new WorkflowException(Stage.FETCH, "invalid request settings");
        }
        OutboundRequest request = OutboundRequest.get(parse(fetch.url(), Stage.FETCH)).header("Accept", "application/json");
        for (var header : fetch.headers()) {
            validateHeader(header);
            request = request.header(header.name(), header.value());
        }
        return request;
    }

    private static URI parse(URI uri, Stage stage) {
        return parse(uri == null ? null : uri.toString(), stage);
    }

    /** A call URL by the workflow rules: http(s), no fragment, at most 8,192 characters. */
    static URI parse(String value) {
        return parse(value, Stage.FETCH);
    }

    private static URI parse(String value, Stage stage) {
        try {
            return HttpUrls.parse(value, CALL_URLS);
        } catch (HttpUrls.InvalidUrlException _) {
            throw new WorkflowException(stage, "invalid HTTP URL");
        }
    }

    private static void validateHeader(WorkflowDraft.Header header) {
        if (header == null || header.name() == null || !header.name().matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+")) {
            throw new WorkflowException(Stage.FETCH, "invalid request header");
        }
        String name = header.name().toLowerCase(Locale.ROOT);
        if (DENIED_HEADERS.contains(name) || name.startsWith("proxy-") || header.value() == null
                || header.value().chars().anyMatch(c -> c == '\r' || c == '\n' || c == 0)) {
            throw new WorkflowException(Stage.FETCH, "invalid request header");
        }
    }

    @Override public void close() {
        shared.close();
        plays.close();
    }
}
