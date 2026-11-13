package com.studyroom.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import com.studyroom.common.error.GlobalExceptionHandler;
import java.nio.charset.StandardCharsets;
import java.sql.SQLTransientConnectionException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.postgresql.util.PSQLState;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.InternalAuthenticationServiceException;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.transaction.CannotCreateTransactionException;
import tools.jackson.databind.json.JsonMapper;

/**
 * What a request whose access token couldn't be checked gets, decided inside the security filter
 * chain, before any controller: the account lookup ran out of pool connections (503, try again), the
 * database couldn't be reached (500), or the token was rejected (401). None of them reveals why.
 */
class ProblemAuthenticationFailureHandlerTest {

    private static final String PATH = "/api/v1/reservations/my";

    private final SecurityProblemWriter problems = new SecurityProblemWriter(
            Clock.fixed(Instant.parse("2026-11-12T10:00:00Z"), ZoneOffset.UTC), JsonMapper.builder().build());
    private final ProblemAuthenticationFailureHandler handler =
            new ProblemAuthenticationFailureHandler(new ProblemAuthenticationEntryPoint(problems), problems);

    @Test
    void anAccountLookupThatGotNoConnectionInTimeIs503WithRetryAfterAndNoChallenge() throws Exception {
        SQLTransientConnectionException timeout = new SQLTransientConnectionException(
                "studyroom-db - Connection is not available, request timed out after 5000ms (total=10, active=10, idle=0, waiting=4)");

        MockHttpServletResponse response = fail(new InternalAuthenticationServiceException("Couldn't load the account",
                new CannotCreateTransactionException("Could not open JPA EntityManager for transaction", timeout)));

        DocumentContext json = problem(response, 503, "SERVER_BUSY");
        assertThat(json.read("$.detail", String.class)).isEqualTo(GlobalExceptionHandler.SERVER_BUSY_DETAIL);
        assertThat(response.getHeader(HttpHeaders.RETRY_AFTER)).isEqualTo("2");
        assertThat(response.getHeader(HttpHeaders.WWW_AUTHENTICATE)).as("the token is fine").isNull();
        assertThat(body(response)).doesNotContain("studyroom-db", "Connection", "total=", "EntityManager", "account");
    }

    @Test
    void anAccountLookupThatCouldntReachTheDatabaseIsStillA500() throws Exception {
        PSQLException refused = new PSQLException("Connection to localhost:5432 refused.", PSQLState.CONNECTION_UNABLE_TO_CONNECT);
        SQLTransientConnectionException timeout = new SQLTransientConnectionException(
                "studyroom-db - Connection is not available, request timed out after 5000ms", "08001", refused);
        timeout.setNextException(refused);

        MockHttpServletResponse response = fail(new InternalAuthenticationServiceException("Couldn't load the account",
                new CannotCreateTransactionException("Could not open JPA EntityManager for transaction", timeout)));

        DocumentContext json = problem(response, 500, "INTERNAL_SERVER_ERROR");
        assertThat(json.read("$.detail", String.class)).isEqualTo(GlobalExceptionHandler.UNEXPECTED_DETAIL);
        assertThat(response.getHeader(HttpHeaders.RETRY_AFTER)).isNull();
        assertThat(response.getHeader(HttpHeaders.WWW_AUTHENTICATE)).isNull();
        assertThat(body(response)).doesNotContain("localhost", "refused", "08001");
    }

    @Test
    void aRejectedTokenIsStillA401WithItsChallenge() throws Exception {
        MockHttpServletResponse response = fail(new InvalidBearerTokenException("The token's account is disabled"));

        problem(response, 401, "INVALID_ACCESS_TOKEN");
        assertThat(response.getHeader(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer error=\"invalid_token\"");
        assertThat(response.getHeader(HttpHeaders.RETRY_AFTER)).isNull();
    }

    // ---- Helpers ----

    private MockHttpServletResponse fail(org.springframework.security.core.AuthenticationException failure)
            throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", PATH);
        MockHttpServletResponse response = new MockHttpServletResponse();
        handler.onAuthenticationFailure(request, response, failure);
        return response;
    }

    private static DocumentContext problem(MockHttpServletResponse response, int status, String code) throws Exception {
        assertThat(response.getStatus()).isEqualTo(status);
        assertThat(MediaType.parseMediaType(response.getContentType()).equalsTypeAndSubtype(MediaType.APPLICATION_PROBLEM_JSON))
                .isTrue();
        DocumentContext json = JsonPath.parse(body(response));
        assertThat(json.read("$.status", Integer.class)).isEqualTo(status);
        assertThat(json.read("$.code", String.class)).isEqualTo(code);
        assertThat(json.read("$.instance", String.class)).isEqualTo(PATH);
        return json;
    }

    private static String body(MockHttpServletResponse response) throws Exception {
        return response.getContentAsString(StandardCharsets.UTF_8);
    }
}
