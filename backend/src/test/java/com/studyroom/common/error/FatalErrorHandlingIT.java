package com.studyroom.common.error;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import com.studyroom.security.TokenService;
import com.studyroom.support.TestcontainersConfiguration;
import com.studyroom.user.Role;
import com.studyroom.user.TestUsers;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * A fatal JVM error thrown while handling a request, over real HTTP in the embedded Tomcat.
 *
 * <p>{@link GlobalExceptionHandler} deliberately declines {@link Error}s, so the error propagates to
 * the servlet container and Spring Boot's fallback error response answers the client. This test
 * checks that the client still gets a 500, and that the fallback reveals nothing: the
 * {@code server.error.*} settings exclude messages, exception names and stack traces.
 *
 * <p>The test-only controller is nested here, so no other context contains it. The request carries
 * a fixture student's access token, so it reaches the controller; Spring Security lets the error
 * dispatch to {@code /error} through, so the fallback keeps its real status.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, TestUsers.class, FatalErrorHandlingIT.ProbeController.class})
class FatalErrorHandlingIT {

    private static final String SECRET = "secret-7f3a";

    @LocalServerPort
    private int port;

    @Autowired
    private TokenService tokens;

    @Autowired
    private TestUsers testUsers;

    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void aFatalErrorReachesTheClientAsAGeneric500FromTheContainer() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/test/fatal-errors"))
                .header(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.issue(testUsers.student().id(), Role.STUDENT).value())
                .GET()
                .build();

        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(500);
        String contentType = response.headers().firstValue(HttpHeaders.CONTENT_TYPE).orElseThrow();
        assertThat(MediaType.parseMediaType(contentType).equalsTypeAndSubtype(MediaType.APPLICATION_JSON))
                .as("Spring Boot's fallback format, not a problem document (content type %s)", contentType)
                .isTrue();

        DocumentContext json = JsonPath.parse(response.body());
        assertThat(json.read("$.status", Integer.class)).isEqualTo(500);
        assertThat(json.read("$.error", String.class)).isEqualTo("Internal Server Error");
        assertThat(json.read("$.path", String.class)).isEqualTo("/test/fatal-errors");
        assertThat(response.body())
                .as("neither the handler nor the fallback describes the error")
                .doesNotContain("\"code\"", "StackOverflowError", "Handler dispatch failed", SECRET,
                        "message", "exception", "trace", "at com.");
    }

    @RestController
    static class ProbeController {

        @GetMapping("/test/fatal-errors")
        void fail() {
            throw new StackOverflowError("simulated, carrying " + SECRET);
        }
    }
}
