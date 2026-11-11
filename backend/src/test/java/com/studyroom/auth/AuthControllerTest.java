package com.studyroom.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import com.studyroom.security.AccessToken;
import com.studyroom.security.JwtConfig;
import com.studyroom.security.SecurityConfig;
import com.studyroom.support.TestClockConfiguration;
import com.studyroom.user.UserService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/**
 * The login endpoint in a web slice, with the application's real security configuration: it's
 * public, needs no CSRF token, validates its input and marks its response as not cacheable.
 */
@WebMvcTest(controllers = AuthController.class)
@Import({SecurityConfig.class, JwtConfig.class, TestClockConfiguration.class})
class AuthControllerTest {

    private static final String LOGIN = "/api/v1/auth/login";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AuthService authService;

    /**
     * Needed by the security configuration, which loads the account of every bearer token. The
     * login itself reads no token, so it never calls this mock.
     */
    @MockitoBean
    private UserService users;

    @Test
    void aSuccessfulLoginReturnsTheTokenAndForbidsCaching() throws Exception {
        when(authService.login("student@example.com", "correct-password")).thenReturn(token());

        MockHttpServletResponse response = login("{\"email\": \"student@example.com\", \"password\": \"correct-password\"}");

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(MediaType.parseMediaType(response.getContentType()).isCompatibleWith(MediaType.APPLICATION_JSON)).isTrue();
        assertThat(JsonPath.parse(body(response)).read("$", Map.class)).isEqualTo(Map.of(
                "accessToken", "header.payload.signature",
                "tokenType", "Bearer",
                "expiresIn", 3600));
        assertThat(response.getHeader(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
        assertThat(response.getHeader(HttpHeaders.PRAGMA)).isEqualTo("no-cache");
        assertThat(response.getHeader(HttpHeaders.SET_COOKIE)).isNull();
    }

    @Test
    void aStaleTokenSentWithTheLoginIsIgnored() throws Exception {
        when(authService.login("student@example.com", "correct-password")).thenReturn(token());

        MockHttpServletResponse response = mockMvc.perform(request(
                        "{\"email\": \"student@example.com\", \"password\": \"correct-password\"}")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer an.expired.or-garbage-token"))
                .andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void rejectedCredentialsReturn401InvalidCredentials() throws Exception {
        when(authService.login("student@example.com", "wrong-password")).thenThrow(new InvalidCredentialsException());

        MockHttpServletResponse response = login("{\"email\": \"student@example.com\", \"password\": \"wrong-password\"}");

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(MediaType.parseMediaType(response.getContentType()).equalsTypeAndSubtype(MediaType.APPLICATION_PROBLEM_JSON)).isTrue();
        DocumentContext json = JsonPath.parse(body(response));
        assertThat(json.read("$.code", String.class)).isEqualTo("INVALID_CREDENTIALS");
        assertThat(json.read("$.detail", String.class)).isEqualTo(InvalidCredentialsException.DETAIL);
        assertThat(json.read("$.instance", String.class)).isEqualTo(LOGIN);
        // The login doesn't use HTTP authentication, so it sends no challenge.
        assertThat(response.getHeader(HttpHeaders.WWW_AUTHENTICATE)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"password\": \"secret-password-1\"}",
            "{\"email\": \"\", \"password\": \"secret-password-1\"}",
            "{\"email\": \"student@example.com\"}",
            "{\"email\": \"student@example.com\", \"password\": \"   \"}"})
    void anIncompleteLoginIsRejectedWithoutEchoingThePassword(String requestBody) throws Exception {
        MockHttpServletResponse response = login(requestBody);

        assertThat(response.getStatus()).isEqualTo(400);
        DocumentContext json = JsonPath.parse(body(response));
        assertThat(json.read("$.code", String.class)).isEqualTo("VALIDATION_FAILED");
        assertThat(json.read("$.fieldErrors", List.class)).isNotEmpty();
        assertThat(body(response)).doesNotContain("secret-password-1");
        verify(authService, never()).login(anyString(), anyString());
    }

    @Test
    void malformedJsonIsRejected() throws Exception {
        MockHttpServletResponse response = login("{\"email\": ");

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(JsonPath.parse(body(response)).read("$.code", String.class)).isEqualTo("MALFORMED_REQUEST");
    }

    private MockHttpServletResponse login(String json) throws Exception {
        return mockMvc.perform(request(json)).andReturn().getResponse();
    }

    private static MockHttpServletRequestBuilder request(String json) {
        return MockMvcRequestBuilders.post(LOGIN).contentType(MediaType.APPLICATION_JSON).content(json);
    }

    private static AccessToken token() {
        return new AccessToken("header.payload.signature",
                Instant.parse("2026-11-10T15:30:00Z"), Instant.parse("2026-11-10T16:30:00Z"));
    }

    private static String body(MockHttpServletResponse response) throws Exception {
        return response.getContentAsString(StandardCharsets.UTF_8);
    }
}
