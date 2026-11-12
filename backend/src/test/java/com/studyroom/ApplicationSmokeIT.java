package com.studyroom;

import static org.assertj.core.api.Assertions.assertThat;

import com.studyroom.security.TokenService;
import com.studyroom.support.TestcontainersConfiguration;
import com.studyroom.user.Role;
import com.studyroom.user.TestUsers;
import java.net.http.HttpClient;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.test.web.servlet.client.RestTestClient;

/**
 * Boots the complete application on a random port and checks over real HTTP that the operational
 * endpoints and the API documentation are served.
 *
 * <p>The application now needs a database, so this test runs against a throwaway PostgreSQL
 * container. Flyway migrates it and Hibernate validates the schema before any check runs.
 *
 * <p>The API docs are off by default. This test turns them on, as the dev profile does;
 * {@code SecurityRulesIT} checks that they stay hidden otherwise.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "springdoc.api-docs.enabled=true",
        "springdoc.swagger-ui.enabled=true"})
@Import({TestcontainersConfiguration.class, TestUsers.class})
class ApplicationSmokeIT {

    @LocalServerPort
    private int port;

    @Autowired
    private TokenService tokens;

    @Autowired
    private TestUsers testUsers;

    private RestTestClient client;

    @BeforeEach
    void createClient() {
        // Never follow redirects, so redirect responses can be asserted directly.
        HttpClient httpClient = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        client = RestTestClient.bindToServer(new JdkClientHttpRequestFactory(httpClient))
                .baseUrl("http://localhost:" + port)
                .build();
    }

    @Test
    void healthEndpointReportsUpWithoutComponentDetails() {
        client.get().uri("/actuator/health")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("UP")
                .jsonPath("$.components").doesNotExist();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/actuator/health/liveness", "/actuator/health/readiness"})
    void healthProbesReportUp(String probePath) {
        client.get().uri(probePath)
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("UP");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/actuator/env", "/actuator/beans", "/actuator/configprops"})
    void sensitiveActuatorEndpointsAreNotExposed(String endpointPath) {
        // Anonymous callers are turned away before the endpoint is even looked up...
        client.get().uri(endpointPath)
                .exchange()
                .expectStatus().isUnauthorized();
        // ...and the endpoints don't exist, even for an administrator.
        client.get().uri(endpointPath)
                .header(HttpHeaders.AUTHORIZATION, bearer(Role.ADMIN))
                .exchange()
                .expectStatus().isNotFound();
    }

    @Test
    void openApiDocumentDescribesThisApi() {
        client.get().uri("/v3/api-docs")
                .exchange()
                .expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)
                .expectBody()
                .jsonPath("$.openapi").<String>value(version -> assertThat(version).startsWith("3."))
                .jsonPath("$.info.title").isEqualTo("Study Room Reservation API")
                .jsonPath("$.info.version").isEqualTo("v1");
    }

    @Test
    void openApiDocumentDeclaresBearerAuthentication() {
        client.get().uri("/v3/api-docs")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.components.securitySchemes.bearerAuth.type").isEqualTo("http")
                .jsonPath("$.components.securitySchemes.bearerAuth.scheme").isEqualTo("bearer")
                .jsonPath("$.components.securitySchemes.bearerAuth.bearerFormat").isEqualTo("JWT")
                .jsonPath("$.security[0].bearerAuth").exists()
                // The login opts out: it's the one operation that needs no token.
                .jsonPath("$.paths['/api/v1/auth/login'].post.security").isArray()
                .jsonPath("$.paths['/api/v1/auth/login'].post.security").isEmpty()
                .jsonPath("$.paths['/api/v1/users/me'].get").exists();
    }

    @Test
    void openApiDocumentDescribesThePublicRegistration() {
        client.get().uri("/v3/api-docs")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.paths['/api/v1/auth/register'].post.security").isArray()
                .jsonPath("$.paths['/api/v1/auth/register'].post.security").isEmpty()
                .jsonPath("$.paths['/api/v1/auth/register'].post.responses['201']").exists()
                .jsonPath("$.components.schemas.RegistrationRequest.properties.email").exists()
                .jsonPath("$.components.schemas.RegistrationRequest.properties.password").exists()
                .jsonPath("$.components.schemas.RegistrationRequest.properties.fullName").exists()
                // The two members that exist only to be rejected aren't advertised.
                .jsonPath("$.components.schemas.RegistrationRequest.properties.role").doesNotExist()
                .jsonPath("$.components.schemas.RegistrationRequest.properties.enabled").doesNotExist();
    }

    @Test
    void openApiDocumentDescribesTheRoomBrowsingApi() {
        String search = "$.paths['/api/v1/rooms'].get";
        String room = "$.paths['/api/v1/rooms/{id}'].get";
        String seats = "$.paths['/api/v1/rooms/{id}/seats'].get";
        String problem = "['application/problem+json'].schema['$ref']";
        client.get().uri("/v3/api-docs")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                // Every room operation needs a token: none opts out of the document's Bearer requirement.
                .jsonPath(search + ".security").doesNotExist()
                .jsonPath(room + ".security").doesNotExist()
                .jsonPath(seats + ".security").doesNotExist()
                // The parameters with their limits, defaults and allowed values.
                .jsonPath(search + ".parameters[?(@.name == 'page')].schema.minimum").isEqualTo(0)
                .jsonPath(search + ".parameters[?(@.name == 'page')].schema.default").isEqualTo(0)
                .jsonPath(search + ".parameters[?(@.name == 'size')].schema.minimum").isEqualTo(1)
                .jsonPath(search + ".parameters[?(@.name == 'size')].schema.maximum").isEqualTo(50)
                .jsonPath(search + ".parameters[?(@.name == 'size')].schema.default").isEqualTo(10)
                .jsonPath(search + ".parameters[?(@.name == 'sort')].schema.pattern").isEqualTo("(name|code|floor|type)(,(asc|desc))?")
                .jsonPath(search + ".parameters[?(@.name == 'sort')].schema.default").isEqualTo("code")
                .jsonPath(search + ".parameters[?(@.name == 'type')].schema.enum").isEqualTo(List.of(List.of("QUIET", "GROUP", "COMPUTER")))
                .jsonPath(search + ".parameters[?(@.name == 'amenity')].schema.items.enum")
                        .isEqualTo(List.of(List.of("WHITEBOARD", "PROJECTOR", "DISPLAY_SCREEN", "MONITOR")))
                .jsonPath(search + ".parameters[?(@.name == 'floor')]").exists()
                .jsonPath(search + ".parameters[?(@.name == 'minSeats')].schema.minimum").isEqualTo(0)
                // Success and error responses, errors as problem documents.
                .jsonPath(search + ".responses['200'].content['*/*'].schema['$ref']")
                        .isEqualTo("#/components/schemas/PageResponseRoomSummaryResponse")
                .jsonPath(search + ".responses['400'].content" + problem).isEqualTo("#/components/schemas/Problem")
                .jsonPath(search + ".responses['401'].content" + problem).isEqualTo("#/components/schemas/Problem")
                .jsonPath(room + ".responses['200'].content['*/*'].schema['$ref']").isEqualTo("#/components/schemas/RoomDetailsResponse")
                .jsonPath(room + ".responses['404'].content" + problem).isEqualTo("#/components/schemas/Problem")
                .jsonPath(seats + ".responses['200'].content['*/*'].schema.items['$ref']").isEqualTo("#/components/schemas/SeatResponse")
                .jsonPath(seats + ".responses['404'].content" + problem).isEqualTo("#/components/schemas/Problem")
                // The documents: the API's fields, and no persistence internals.
                .jsonPath("$.components.schemas.PageResponseRoomSummaryResponse.properties.totalElements").exists()
                .jsonPath("$.components.schemas.PageResponseRoomSummaryResponse.properties.totalPages").exists()
                .jsonPath("$.components.schemas.RoomSummaryResponse.properties.activeSeats").exists()
                .jsonPath("$.components.schemas.RoomSummaryResponse.properties.version").doesNotExist()
                .jsonPath("$.components.schemas.RoomDetailsResponse.properties.totalSeats").exists()
                .jsonPath("$.components.schemas.RoomDetailsResponse.properties.openingHours['$ref']")
                        .isEqualTo("#/components/schemas/OpeningHours")
                .jsonPath("$.components.schemas.RoomDetailsResponse.properties.createdAt").doesNotExist()
                .jsonPath("$.components.schemas.SeatResponse.properties.hasPowerOutlet").exists()
                .jsonPath("$.components.schemas.Problem.properties.code").exists()
                .jsonPath("$.components.schemas.Problem.properties.fieldErrors").exists();
    }

    @Test
    void swaggerUiShortcutRedirectsToTheUiPage() {
        client.get().uri("/swagger-ui.html")
                .exchange()
                .expectStatus().is3xxRedirection()
                .expectHeader().value(HttpHeaders.LOCATION,
                        location -> assertThat(location).contains("/swagger-ui/index.html"));
    }

    @Test
    void swaggerUiPageIsServed() {
        client.get().uri("/swagger-ui/index.html")
                .exchange()
                .expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith(MediaType.TEXT_HTML)
                .expectBody(String.class)
                .value(html -> assertThat(html).contains("<div id=\"swagger-ui\">"));
    }

    @Test
    void unknownPathsAnswerWithAProblemDocument() {
        client.get().uri("/api/v1/no-such-endpoint")
                .header(HttpHeaders.AUTHORIZATION, bearer(Role.STUDENT))
                .exchange()
                .expectStatus().isNotFound()
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)
                .expectBody()
                .jsonPath("$.title").isEqualTo("Not Found")
                .jsonPath("$.status").isEqualTo(404)
                .jsonPath("$.code").isEqualTo("RESOURCE_NOT_FOUND")
                .jsonPath("$.instance").isEqualTo("/api/v1/no-such-endpoint")
                .jsonPath("$.timestamp").exists();
    }

    @Test
    void swaggerUiLoadsThisApplicationsApiDocument() {
        client.get().uri("/v3/api-docs/swagger-config")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.url").isEqualTo("/v3/api-docs");
    }

    /**
     * An Authorization header for a new fixture account with this role. The account must exist:
     * every request is authorized with its account as stored in the database.
     */
    private String bearer(Role role) {
        return "Bearer " + tokens.issue(testUsers.withRole(role).id(), role).value();
    }
}
