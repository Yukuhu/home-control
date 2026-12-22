package dev.andre.homecontrol.web;

import dev.andre.homecontrol.testsupport.FullAppTest;
import dev.andre.homecontrol.themes.ThemeCatalog;
import jakarta.servlet.RequestDispatcher;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A page that cannot be shown is still a page of Home Control, with a way back; a script gets an answer it can show. */
class ErrorPageEndToEndTest extends FullAppTest {

    /** What a browser sends for a link or a form. */
    private static final String PAGE = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8";

    @LocalServerPort
    int port;

    @Autowired
    MockMvc mockMvc;

    @Autowired
    ThemeCatalog themes;

    private final HttpClient http = HttpClient.newHttpClient();

    private HttpResponse<String> send(String method, String path, String accept) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(10)).header("Accept", accept)
                .method(method, HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void assertPageOfTheApp(HttpResponse<String> response) {
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(type ->
                assertThat(type).startsWith(MediaType.TEXT_HTML_VALUE));
        assertThat(response.headers().firstValue("Content-Security-Policy")).isPresent();
        assertThat(response.body()).contains("<a class=\"button primary\" href=\"/\">Back to Home</a>")
                .contains("href=\"/setup\"").doesNotContain("Whitelabel");
    }

    @Test
    void aPageThatDoesNotExistIsAnsweredWithTheThemedErrorPage() throws Exception {
        HttpResponse<String> response = send("GET", "/no-such-page", PAGE);

        assertThat(response.statusCode()).isEqualTo(404);
        assertPageOfTheApp(response);
        assertThat(response.body()).contains("There is nothing here.")
                .contains(themes.require("default").stylesheet());
    }

    @Test
    void aRefusedPageRequestShowsItsReason() throws Exception {
        HttpResponse<String> response = send("GET", "/rails/none/none", PAGE);

        assertThat(response.statusCode()).isEqualTo(404);
        assertPageOfTheApp(response);
        assertThat(response.headers().firstValue(ErrorAdvice.OWN_ANSWER)).isPresent();
        assertThat(response.body()).contains("<p>No such rail</p>");
    }

    /** As when the device was forgotten in another tab meanwhile. */
    @Test
    void aFormForADeviceThatIsGoneSaysSoOnThePage() throws Exception {
        HttpResponse<String> response = send("POST", "/setup/devices/gone/mac", PAGE);

        assertThat(response.statusCode()).isEqualTo(404);
        assertPageOfTheApp(response);
        assertThat(response.body()).contains("<p>No device with id gone</p>");
    }

    @Test
    void aFormTheServerCannotReadSaysThatItWasNotTaken() throws Exception {
        HttpResponse<String> response = send("POST", "/setup/forget", PAGE);

        assertThat(response.statusCode()).isEqualTo(400);
        assertPageOfTheApp(response);
        assertThat(response.body()).contains("That did not work.");
    }

    @Test
    void aScriptGetsTheReasonAsPlainText() throws Exception {
        HttpResponse<String> response = send("GET", "/rails/none/none", "*/*");

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(type ->
                assertThat(type).startsWith(MediaType.TEXT_PLAIN_VALUE));
        assertThat(response.body()).isEqualTo("No such rail");
    }

    /** An exception's own message may name a file, an address or worse, so the page only points at the log. */
    @Test
    void aCrashDoesNotShowTheExceptionsMessage() throws Exception {
        String page = mockMvc.perform(get("/error").accept(MediaType.TEXT_HTML)
                        .requestAttr(RequestDispatcher.ERROR_STATUS_CODE, 500)
                        .requestAttr(RequestDispatcher.ERROR_MESSAGE, "token abc123")
                        .requestAttr(RequestDispatcher.ERROR_EXCEPTION, new IllegalStateException("token abc123")))
                .andExpect(status().isInternalServerError()).andReturn().getResponse().getContentAsString();

        assertThat(page).contains("Something went wrong.").contains("server's log").doesNotContain("abc123");
    }
}
