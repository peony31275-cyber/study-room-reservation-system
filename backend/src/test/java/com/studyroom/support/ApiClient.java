package com.studyroom.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import com.studyroom.security.TokenService;
import com.studyroom.user.TestUsers.TestUser;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import org.springframework.http.MediaType;
import tools.jackson.databind.json.JsonMapper;

/**
 * Real HTTP calls to the application under test, for integration tests: a JSON body or none, a
 * Bearer token or none, and the reply with its status, headers and body. Safe to share between
 * threads, so concurrency tests send their requests through one client.
 */
public final class ApiClient {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpClient http = HttpClient.newHttpClient();
    private final String baseUrl;

    public ApiClient(int port) {
        this.baseUrl = "http://localhost:" + port;
    }

    /** A real access token for a committed fixture account, as the login would issue it. */
    public static String tokenFor(TokenService tokens, TestUser user) {
        return tokens.issue(user.id(), user.role()).value();
    }

    public Reply get(String path, String token) {
        return send("GET", path, token, null);
    }

    public Reply post(String path, String token, Object body) {
        return send("POST", path, token, body);
    }

    public Reply patch(String path, String token, Object body) {
        return send("PATCH", path, token, body);
    }

    public Reply delete(String path, String token) {
        return send("DELETE", path, token, null);
    }

    /**
     * @param token {@code null} for an anonymous request
     * @param body  {@code null} for none; a {@code String} is sent as it is, anything else as JSON
     */
    public Reply send(String method, String path, String token, Object body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + path));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        if (body == null) {
            request.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            String json = body instanceof String text ? text : JSON.writeValueAsString(body);
            request.header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                    .method(method, HttpRequest.BodyPublishers.ofString(json));
        }
        try {
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new Reply(method + " " + path, response.statusCode(), response.body(), response.headers());
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    /** A reply. {@code request} names the request it answers, for assertion messages. */
    public record Reply(String request, int status, String body, HttpHeaders headers) {

        /** Asserts the status, and returns the JSON body. */
        public DocumentContext expect(int expectedStatus) {
            assertThat(status).as("%s: %s", request, body).isEqualTo(expectedStatus);
            return JsonPath.parse(body);
        }

        /** Asserts the whole JSON body is a problem document with this status and code, and returns it. */
        public DocumentContext problem(int expectedStatus, String code) {
            DocumentContext json = expect(expectedStatus);
            assertThat(headers.firstValue("Content-Type")).hasValueSatisfying(type ->
                    assertThat(MediaType.parseMediaType(type).equalsTypeAndSubtype(MediaType.APPLICATION_PROBLEM_JSON))
                            .isTrue());
            assertThat(json.read("$.status", Integer.class)).isEqualTo(expectedStatus);
            assertThat(json.read("$.code", String.class)).as(body).isEqualTo(code);
            return json;
        }

        /** The {@code code} of a problem document, or {@code null} for any other body. */
        public String code() {
            try {
                return JsonPath.parse(body).read("$.code", String.class);
            } catch (RuntimeException notAProblem) {
                return null;
            }
        }

        /** The JSON body as an object. */
        public Map<String, Object> object() {
            return JsonPath.parse(body).read("$");
        }
    }
}
