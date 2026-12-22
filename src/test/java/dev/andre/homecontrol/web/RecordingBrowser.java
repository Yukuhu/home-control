package dev.andre.homecontrol.web;

import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * One browser with its session, on {@link MockMvc}, that keeps everything it receives: each answer's body, headers,
 * error message and flash attributes. It follows a form's redirect within the application, as a browser does, so what a
 * flash attribute puts on the next page is kept too.
 */
final class RecordingBrowser {

    /** What was asked for, and all that came back as one text. */
    record Received(String request, String text) {
    }

    private final MockMvc mvc;
    private final MockHttpSession session = new MockHttpSession();
    private final List<Received> received = new CopyOnWriteArrayList<>();

    RecordingBrowser(MockMvc mvc) {
        this.mvc = mvc;
    }

    List<Received> received() {
        return List.copyOf(received);
    }

    /** Keeps {@code text} that reached the browser by another way, such as an event stream. */
    void alsoReceived(String request, String text) {
        received.add(new Received(request, text));
    }

    /** {@code path} with its query, encoded. */
    MvcResult open(String path) throws Exception {
        return send("GET " + path, get(URI.create(path)));
    }

    /** Submits a form and follows a redirect to a page of the application. */
    MvcResult submit(String path, Map<String, String> form) throws Exception {
        MockHttpServletRequestBuilder request = post(URI.create(path));
        form.forEach(request::param);
        MvcResult result = send("POST " + path, request);
        String location = result.getResponse().getRedirectedUrl();
        if (location != null && location.startsWith("/")) {
            open(location.split("#", 2)[0]);
        }
        return result;
    }

    static String body(MvcResult result) {
        return new String(result.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
    }

    private MvcResult send(String name, MockHttpServletRequestBuilder request) throws Exception {
        MvcResult result = mvc.perform(request.session(session)).andReturn();
        MockHttpServletResponse response = result.getResponse();
        StringBuilder text = new StringBuilder("status ").append(response.getStatus());
        response.getHeaderNames().forEach(header ->
                text.append('\n').append(header).append(": ").append(response.getHeaders(header)));
        if (response.getErrorMessage() != null) {
            text.append("\nerror: ").append(response.getErrorMessage());
        }
        result.getFlashMap().forEach((attribute, value) ->
                text.append("\nflash ").append(attribute).append(": ").append(value));
        alsoReceived(name, text.append("\n\n").append(body(result)).toString());
        return result;
    }
}
