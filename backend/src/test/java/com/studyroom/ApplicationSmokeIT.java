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
    void openApiDocumentDescribesTheAdministrationApi() {
        String rooms = "$.paths['/api/v1/admin/rooms']";
        String room = "$.paths['/api/v1/admin/rooms/{id}']";
        String status = "$.paths['/api/v1/admin/rooms/{id}/status'].patch";
        String seats = "$.paths['/api/v1/admin/rooms/{id}/seats'].post";
        String seat = "$.paths['/api/v1/admin/seats/{id}'].patch";
        String problem = "['application/problem+json'].schema['$ref']";
        String json = ".requestBody.content['application/json'].schema['$ref']";
        String schemas = "$.components.schemas.";
        String problemSchema = "#/components/schemas/Problem";
        client.get().uri("/v3/api-docs")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                // Every operation needs a token, and documents 401 and 403 as problem documents.
                .jsonPath(rooms + ".get.security").doesNotExist()
                .jsonPath(seat + ".security").doesNotExist()
                .jsonPath(rooms + ".get.responses['401'].content" + problem).isEqualTo(problemSchema)
                .jsonPath(rooms + ".get.responses['403'].content" + problem).isEqualTo(problemSchema)
                .jsonPath(seats + ".responses['403'].content" + problem).isEqualTo(problemSchema)
                .jsonPath(seat + ".responses['401'].content" + problem).isEqualTo(problemSchema)
                // The caller is never mistaken for a parameter.
                .jsonPath(rooms + ".post.parameters").doesNotExist()
                .jsonPath(room + ".patch.parameters[*].name").isEqualTo(List.of("id"))
                .jsonPath(status + ".parameters[*].name").isEqualTo(List.of("id"))
                // Operations, bodies and answers.
                .jsonPath(rooms + ".get.parameters[?(@.name == 'active')].schema.type").isEqualTo(List.of("boolean"))
                .jsonPath(rooms + ".get.responses['200'].content['*/*'].schema['$ref']")
                        .isEqualTo("#/components/schemas/PageResponseAdminRoomSummaryResponse")
                .jsonPath(rooms + ".post" + json).isEqualTo("#/components/schemas/CreateRoomRequest")
                .jsonPath(rooms + ".post.responses['201'].content['*/*'].schema['$ref']")
                        .isEqualTo("#/components/schemas/AdminRoomDetailsResponse")
                .jsonPath(rooms + ".post.responses['409'].content" + problem).isEqualTo(problemSchema)
                .jsonPath(room + ".patch" + json).isEqualTo("#/components/schemas/UpdateRoomRequest")
                .jsonPath(room + ".patch.responses['409'].content" + problem).isEqualTo(problemSchema)
                .jsonPath(status + json).isEqualTo("#/components/schemas/UpdateRoomStatusRequest")
                .jsonPath(seats + json).isEqualTo("#/components/schemas/CreateSeatsRequest")
                .jsonPath(seats + ".responses['201'].content['*/*'].schema.items['$ref']")
                        .isEqualTo("#/components/schemas/AdminSeatResponse")
                .jsonPath(seat + json).isEqualTo("#/components/schemas/UpdateSeatRequest")
                .jsonPath(seat + ".responses['409'].content" + problem).isEqualTo(problemSchema)
                .jsonPath(room + ".delete").doesNotExist()
                // Request schemas: required fields and limits as clients may send them.
                .jsonPath(schemas + "CreateRoomRequest.required").isEqualTo(List.of("code", "floor", "name", "openingHours", "roomType"))
                .jsonPath(schemas + "CreateRoomRequest.properties.code.minLength").isEqualTo(1)
                .jsonPath(schemas + "CreateRoomRequest.properties.code.maxLength").isEqualTo(20)
                // Any case: the pattern describes what a client may send, not only the stored form.
                .jsonPath(schemas + "CreateRoomRequest.properties.code.pattern").isEqualTo("([A-Za-z0-9]+(-[A-Za-z0-9]+)*)?")
                .jsonPath(schemas + "CreateRoomRequest.properties.name.minLength").isEqualTo(1)
                .jsonPath(schemas + "CreateRoomRequest.properties.name.maxLength").isEqualTo(100)
                .jsonPath(schemas + "CreateRoomRequest.properties.description.maxLength").isEqualTo(500)
                .jsonPath(schemas + "CreateRoomRequest.properties.floor.minimum").isEqualTo(-10)
                .jsonPath(schemas + "CreateRoomRequest.properties.floor.maximum").isEqualTo(200)
                .jsonPath(schemas + "CreateRoomRequest.properties.active.default").isEqualTo(true)
                .jsonPath(schemas + "UpdateRoomRequest.required").isEqualTo(List.of("version"))
                .jsonPath(schemas + "UpdateRoomRequest.properties.code.minLength").isEqualTo(1)
                .jsonPath(schemas + "UpdateRoomRequest.properties.version.minimum").isEqualTo(0)
                .jsonPath(schemas + "UpdateRoomStatusRequest.required").isEqualTo(List.of("active", "version"))
                .jsonPath(schemas + "CreateSeatsRequest.properties.seats.minItems").isEqualTo(1)
                .jsonPath(schemas + "CreateSeatsRequest.properties.seats.maxItems").isEqualTo(200)
                .jsonPath(schemas + "NewSeat.properties.label.minLength").isEqualTo(1)
                .jsonPath(schemas + "NewSeat.properties.label.maxLength").isEqualTo(10)
                .jsonPath(schemas + "NewSeat.required").isEqualTo(List.of("label"))
                .jsonPath(schemas + "UpdateSeatRequest.properties.label.minLength").isEqualTo(1)
                .jsonPath(schemas + "UpdateSeatRequest.required").isEqualTo(List.of("version"))
                .jsonPath(schemas + "OpeningHours.required").isEqualTo(List.of("closesAt", "opensAt"))
                // Members that exist only to be rejected aren't advertised.
                .jsonPath(schemas + "UpdateRoomRequest.properties.active").doesNotExist()
                .jsonPath(schemas + "UpdateSeatRequest.properties.roomId").doesNotExist()
                // Responses carry the status, the versions and the seats.
                .jsonPath(schemas + "AdminRoomSummaryResponse.properties.active").exists()
                .jsonPath(schemas + "AdminRoomSummaryResponse.properties.version").exists()
                .jsonPath(schemas + "AdminRoomDetailsResponse.properties.seats.items['$ref']")
                        .isEqualTo("#/components/schemas/AdminSeatResponse")
                .jsonPath(schemas + "AdminRoomDetailsResponse.properties.createdAt.format").isEqualTo("date-time")
                .jsonPath(schemas + "AdminSeatResponse.properties.version").exists()
                .jsonPath(schemas + "AdminSeatResponse.properties.roomId").exists();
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
