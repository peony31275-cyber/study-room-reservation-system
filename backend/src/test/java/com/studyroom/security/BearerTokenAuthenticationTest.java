package com.studyroom.security;

import static com.studyroom.security.SecurityProbes.ADMIN_PROBE;
import static com.studyroom.security.SecurityProbes.ADMIN_SERVICE;
import static com.studyroom.security.SecurityProbes.WHOAMI;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import com.studyroom.common.error.GlobalExceptionHandler;
import com.studyroom.support.TestClockConfiguration;
import com.studyroom.support.TestJwts;
import com.studyroom.user.AccountStatus;
import com.studyroom.user.Role;
import com.studyroom.user.UserService;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.transaction.CannotCreateTransactionException;

/**
 * Bearer-token authentication in a web slice: the application's real security configuration, the
 * test probes ({@link SecurityProbes}), and a mocked account lookup. It shows when the database is
 * asked, and how each answer is turned into a response, including a lookup that fails.
 */
@WebMvcTest(controllers = SecurityProbes.ProbeController.class)
@Import({SecurityConfig.class, JwtConfig.class, TokenService.class, TestClockConfiguration.class, SecurityProbes.class})
class BearerTokenAuthenticationTest {

    private static final long USER_ID = 42;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private TokenService tokens;

    @Autowired
    private JwtProperties jwtProperties;

    @Autowired
    private Clock clock;

    @MockitoBean
    private UserService users;

    // ---- The database decides, on every request ----

    @Test
    void aValidTokenIsAuthorizedWithTheStoredRoleNotWithItsClaim() throws Exception {
        stored(Role.STUDENT, true);
        String outdatedAdminToken = token(Role.ADMIN);

        MockHttpServletResponse whoAmI = get(WHOAMI, outdatedAdminToken);

        assertThat(whoAmI.getStatus()).isEqualTo(200);
        assertThat(JsonPath.parse(body(whoAmI)).read("$", Map.class)).isEqualTo(Map.of("id", 42, "role", "STUDENT"));
        assertProblem(get(ADMIN_PROBE, outdatedAdminToken), 403, "ACCESS_DENIED", ADMIN_PROBE);
        assertProblem(get(ADMIN_SERVICE, outdatedAdminToken), 403, "ACCESS_DENIED", ADMIN_SERVICE);
    }

    @Test
    void aPromotedAccountReachesAdminFunctionsWithItsEarlierToken() throws Exception {
        stored(Role.ADMIN, true);
        String studentToken = token(Role.STUDENT);

        assertThat(get(ADMIN_PROBE, studentToken).getStatus()).isEqualTo(200);
        assertThat(get(ADMIN_SERVICE, studentToken).getStatus()).isEqualTo(200);
    }

    @Test
    void eachRequestReadsTheAccountAgain() throws Exception {
        String token = token(Role.STUDENT);
        when(users.findAccountStatus(USER_ID))
                .thenReturn(Optional.of(new AccountStatus(USER_ID, Role.STUDENT, true)))
                .thenReturn(Optional.of(new AccountStatus(USER_ID, Role.ADMIN, true)))
                .thenReturn(Optional.of(new AccountStatus(USER_ID, Role.ADMIN, false)));

        assertThat(get(ADMIN_PROBE, token).getStatus()).as("a student").isEqualTo(403);
        assertThat(get(ADMIN_PROBE, token).getStatus()).as("promoted").isEqualTo(200);
        assertThat(get(ADMIN_PROBE, token).getStatus()).as("disabled").isEqualTo(401);
        verify(users, times(3)).findAccountStatus(USER_ID);
    }

    // ---- Accounts that may no longer be used ----

    @Test
    void disabledAndDeletedAccountsGetTheSameInvalidTokenAnswer() throws Exception {
        String token = token(Role.ADMIN);

        stored(Role.ADMIN, false);
        MockHttpServletResponse disabled = get(ADMIN_PROBE, token);
        when(users.findAccountStatus(USER_ID)).thenReturn(Optional.empty());
        MockHttpServletResponse deleted = get(ADMIN_PROBE, token);

        for (MockHttpServletResponse response : List.of(disabled, deleted)) {
            DocumentContext json = assertProblem(response, 401, "INVALID_ACCESS_TOKEN", ADMIN_PROBE);
            assertThat(json.read("$.detail", String.class)).isEqualTo(ProblemAuthenticationEntryPoint.INVALID_TOKEN_DETAIL);
            assertThat(response.getHeader(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer error=\"invalid_token\"");
        }
        // The clock is fixed, so even the timestamps match: nothing tells the two cases apart.
        assertThat(body(disabled)).isEqualTo(body(deleted));
    }

    // ---- The lookup fails: access is denied ----

    @ParameterizedTest
    @MethodSource("lookupFailures")
    void whenTheAccountCantBeReadTheRequestIsDeniedWithA500(RuntimeException failure) throws Exception {
        when(users.findAccountStatus(USER_ID)).thenThrow(failure);

        MockHttpServletResponse response = get(ADMIN_PROBE, token(Role.ADMIN));

        DocumentContext json = assertProblem(response, 500, "INTERNAL_SERVER_ERROR", ADMIN_PROBE);
        assertThat(json.read("$.title", String.class)).isEqualTo("Internal Server Error");
        assertThat(json.read("$.detail", String.class)).isEqualTo(GlobalExceptionHandler.UNEXPECTED_DETAIL);
        assertThat(response.getHeader(HttpHeaders.WWW_AUTHENTICATE)).as("no challenge: the token isn't at fault").isNull();
        assertThat(body(response)).doesNotContain(failure.getMessage(), failure.getClass().getSimpleName(), "Exception");
    }

    static Stream<RuntimeException> lookupFailures() {
        return Stream.of(
                new CannotCreateTransactionException("Could not open JPA EntityManager for transaction"),
                new DataAccessResourceFailureException("Connection to localhost:5432 refused"),
                new QueryTimeoutException("canceling statement due to statement timeout"),
                new IllegalStateException("a bug in the lookup"));
    }

    // ---- When the database isn't asked at all ----

    @Test
    void requestsWithoutATokenNeverReachTheDatabase() throws Exception {
        assertProblem(get(WHOAMI, null), 401, "AUTHENTICATION_REQUIRED", WHOAMI);

        verifyNoInteractions(users);
    }

    @Test
    void invalidTokensAreRejectedBeforeAnyAccountIsLookedUp() throws Exception {
        // Forged, expired or garbled tokens can't make the server query the database.
        Map<String, Object> claims = TestJwts.validClaims(jwtProperties.issuer(), clock.instant());
        Map<String, Object> expired = TestJwts.validClaims(jwtProperties.issuer(), clock.instant().minus(Duration.ofHours(2)));
        byte[] otherKey = new byte[32];
        new SecureRandom().nextBytes(otherKey);
        Map<String, Object> promoted = TestJwts.payload(token(Role.STUDENT));
        promoted.put("role", "ADMIN");

        List<String> invalidTokens = List.of(
                "not-a-jwt",
                TestJwts.hs256(claims, otherKey),
                TestJwts.unsigned(claims),
                TestJwts.hs256(expired, jwtProperties.signingKey().getEncoded()),
                TestJwts.withPayload(token(Role.STUDENT), promoted));

        for (String invalidToken : invalidTokens) {
            assertProblem(get(WHOAMI, invalidToken), 401, "INVALID_ACCESS_TOKEN", WHOAMI);
        }
        verifyNoInteractions(users);
    }

    // ---- Helpers ----

    private void stored(Role role, boolean enabled) {
        when(users.findAccountStatus(USER_ID)).thenReturn(Optional.of(new AccountStatus(USER_ID, role, enabled)));
    }

    /** A genuine token for account 42, carrying this role claim. */
    private String token(Role roleClaim) {
        return tokens.issue(USER_ID, roleClaim).value();
    }

    private MockHttpServletResponse get(String path, String accessToken) throws Exception {
        MockHttpServletRequestBuilder request = MockMvcRequestBuilders.get(path);
        if (accessToken != null) {
            request.header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken);
        }
        return mockMvc.perform(request).andReturn().getResponse();
    }

    private static DocumentContext assertProblem(MockHttpServletResponse response, int status, String code, String instance)
            throws Exception {
        assertThat(response.getStatus()).as(body(response)).isEqualTo(status);
        assertThat(MediaType.parseMediaType(response.getContentType()).equalsTypeAndSubtype(MediaType.APPLICATION_PROBLEM_JSON))
                .isTrue();
        DocumentContext json = JsonPath.parse(body(response));
        assertThat(json.read("$.status", Integer.class)).isEqualTo(status);
        assertThat(json.read("$.code", String.class)).isEqualTo(code);
        assertThat(json.read("$.instance", String.class)).isEqualTo(instance);
        assertThat(json.read("$.type", String.class)).isEqualTo("about:blank");
        assertThat(json.read("$.timestamp", String.class)).isNotBlank();
        return json;
    }

    private static String body(MockHttpServletResponse response) throws Exception {
        return response.getContentAsString(StandardCharsets.UTF_8);
    }
}
