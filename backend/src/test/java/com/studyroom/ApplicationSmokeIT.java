package com.studyroom;

import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;

import com.studyroom.security.TokenService;
import com.studyroom.support.TestcontainersConfiguration;
import com.studyroom.user.Role;
import com.studyroom.user.TestUsers;
import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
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
import tools.jackson.databind.json.JsonMapper;

/**
 * Boots the complete application on a random port and checks over real HTTP that the operational
 * endpoints and the API documentation are served.
 *
 * <p>The application now needs a database, so this test runs against a throwaway PostgreSQL
 * container. Flyway migrates it and Hibernate validates the schema before any check runs.
 *
 * <p>The API docs are off by default. This test turns them on, as the dev profile does;
 * {@code SecurityRulesIT} checks that they stay hidden otherwise. The OpenAPI document is checked
 * against the controllers as a contract: every operation with exactly its parameters, the errors it
 * can answer as problem documents, and only the API's own types as schemas.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "springdoc.api-docs.enabled=true",
        "springdoc.swagger-ui.enabled=true"})
@Import({TestcontainersConfiguration.class, TestUsers.class})
class ApplicationSmokeIT {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String PROBLEM_SCHEMA = "#/components/schemas/Problem";

    /**
     * Every operation the API has, with the parameters a client sends, in any order. A new endpoint
     * fails the test until it's added here. The caller never appears: it comes from the token.
     */
    private static final Map<String, List<String>> OPERATIONS = Map.ofEntries(
            entry("POST /api/v1/auth/register", List.of()),
            entry("POST /api/v1/auth/login", List.of()),
            entry("GET /api/v1/users/me", List.of()),
            entry("GET /api/v1/rooms", List.of("floor", "type", "amenity", "minSeats", "page", "size", "sort")),
            entry("GET /api/v1/rooms/{id}", List.of("id")),
            entry("GET /api/v1/rooms/{id}/seats", List.of("id")),
            entry("GET /api/v1/admin/rooms", List.of("active", "floor", "type", "amenity", "minSeats", "page", "size", "sort")),
            entry("POST /api/v1/admin/rooms", List.of()),
            entry("GET /api/v1/admin/rooms/{id}", List.of("id")),
            entry("PATCH /api/v1/admin/rooms/{id}", List.of("id")),
            entry("PATCH /api/v1/admin/rooms/{id}/status", List.of("id")),
            entry("POST /api/v1/admin/rooms/{id}/seats", List.of("id")),
            entry("PATCH /api/v1/admin/seats/{id}", List.of("id")),
            entry("GET /api/v1/rooms/{id}/availability", List.of("id", "startTime", "endTime")),
            entry("POST /api/v1/reservations", List.of()),
            entry("GET /api/v1/reservations/my", List.of("status", "from", "to", "page", "size", "sort")),
            entry("GET /api/v1/reservations/{id}", List.of("id")),
            entry("DELETE /api/v1/reservations/{id}", List.of("id")),
            entry("POST /api/v1/reservations/{id}/check-in", List.of("id")),
            entry("GET /api/v1/admin/reservations",
                    List.of("userId", "roomId", "seatId", "status", "from", "to", "page", "size", "sort")),
            entry("DELETE /api/v1/admin/reservations/{id}", List.of("id", "reason")));

    /** The request and response documents of the API, and nothing else: no entity, no security type. */
    private static final List<String> SCHEMAS = List.of("Problem",
            "LoginRequest", "AccessTokenResponse", "RegistrationRequest", "RegistrationResponse", "UserResponse",
            "PageResponseRoomSummaryResponse", "RoomSummaryResponse", "RoomDetailsResponse", "SeatResponse", "OpeningHours",
            "PageResponseAdminRoomSummaryResponse", "AdminRoomSummaryResponse", "AdminRoomDetailsResponse", "AdminSeatResponse",
            "CreateRoomRequest", "UpdateRoomRequest", "UpdateRoomStatusRequest", "CreateSeatsRequest", "NewSeat",
            "UpdateSeatRequest",
            "RoomAvailabilityResponse", "AvailableSeatResponse",
            "CreateReservationRequest", "ReservationResponse", "ReservedRoom", "ReservedSeat", "PageResponseReservationResponse",
            "AdminReservationResponse", "ReservationOwner", "PageResponseAdminReservationResponse");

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
    void openApiDocumentListsEveryOperationWithExactlyTheParametersClientsSend() {
        Map<String, Object> docs = apiDocs();

        Map<String, List<String>> documented = new TreeMap<>();
        operations(docs).forEach(operation -> documented.put(operation.key(), operation.parameters().stream()
                .map(parameter -> (String) parameter.get("name")).toList()));

        assertThat(documented.keySet()).containsExactlyInAnyOrderElementsOf(OPERATIONS.keySet());
        OPERATIONS.forEach((operation, parameters) -> assertThat(documented.get(operation))
                .as("the parameters of %s", operation)
                .containsExactlyInAnyOrderElementsOf(parameters));
        operations(docs).forEach(operation -> operation.parameters().forEach(parameter -> assertThat(parameter.get("in"))
                .as("where %s of %s is sent", parameter.get("name"), operation.key())
                .isEqualTo("id".equals(parameter.get("name")) ? "path" : "query")));
        // The caller, which springdoc would otherwise take for a required query parameter, has no schema either.
        assertThat(map(map(docs.get("components")).get("schemas"))).doesNotContainKey("CurrentUser");
    }

    @Test
    void openApiDocumentDescribesTheApisOwnTypesOnly() {
        Map<String, Object> schemas = map(map(apiDocs().get("components")).get("schemas"));

        assertThat(schemas.keySet()).containsExactlyInAnyOrderElementsOf(SCHEMAS);
    }

    /**
     * The errors each kind of operation can answer, all as problem documents: 401 unless it's
     * public, 403 for the administration API, 400 when it takes input, 404 when it addresses a
     * resource by id, 409 when it writes (except the login). Successful responses are JSON.
     */
    @Test
    void everyOperationDocumentsTheErrorsItCanAnswerAsProblemDocuments() {
        operations(apiDocs()).forEach(operation -> {
            Map<String, Object> spec = operation.spec();
            boolean isPublic = spec.containsKey("security");   // an empty security list opts out of the Bearer requirement
            Set<String> expected = new TreeSet<>();
            if (!isPublic) {
                expected.add("401");
            }
            if (operation.path().startsWith("/api/v1/admin/")) {
                expected.add("403");
            }
            if (spec.containsKey("requestBody") || !operation.parameters().isEmpty()) {
                expected.add("400");
            }
            if (operation.path().contains("{id}")) {
                expected.add("404");
            }
            if (!operation.method().equals("GET") && !operation.path().equals("/api/v1/auth/login")) {
                expected.add("409");
            }
            Map<String, Object> responses = map(spec.get("responses"));

            assertThat(responses.keySet()).as("the responses of %s", operation.key()).containsAll(expected);
            assertThat(spec.get("summary")).as("the summary of %s", operation.key()).asString().isNotBlank();
            responses.forEach((status, response) -> {
                Map<String, Object> content = map(map(response).get("content"));
                if (status.startsWith("2")) {
                    assertThat(content.keySet()).as("%s %s", operation.key(), status).containsExactly("application/json");
                } else {
                    assertThat(content.keySet()).as("%s %s", operation.key(), status).containsExactly("application/problem+json");
                    assertThat(map(map(content.get("application/problem+json")).get("schema")))
                            .as("%s %s", operation.key(), status).containsEntry("$ref", PROBLEM_SCHEMA);
                }
            });
        });
    }

    @Test
    void operationsAreGroupedUnderDescribedTags() {
        Map<String, Object> docs = apiDocs();
        // Each path starts with exactly one of these prefixes. Availability extends a room's path,
        // and is documented with the room browsing operations.
        Map<String, String> tagOfPath = Map.of("/api/v1/auth/", "Authentication", "/api/v1/users/", "Account",
                "/api/v1/rooms", "Rooms", "/api/v1/admin/rooms", "Room administration",
                "/api/v1/admin/seats", "Room administration", "/api/v1/reservations", "Reservations",
                "/api/v1/admin/reservations", "Reservation administration");

        assertThat(listOfMaps(docs.get("tags")))
                .allSatisfy(tag -> assertThat(tag.get("description")).asString().isNotBlank())
                .extracting(tag -> tag.get("name"))
                .containsExactlyInAnyOrderElementsOf(new TreeSet<>(tagOfPath.values()));
        operations(docs).forEach(operation -> assertThat(operation.spec().get("tags"))
                .as("the tags of %s", operation.key())
                .isEqualTo(tagOfPath.entrySet().stream()
                        .filter(prefix -> operation.path().startsWith(prefix.getKey()))
                        .map(Map.Entry::getValue)
                        .toList()));
    }

    @Test
    void openApiDocumentDescribesAuthenticationAndTheAccount() {
        String login = "$.paths['/api/v1/auth/login'].post";
        String register = "$.paths['/api/v1/auth/register'].post";
        String me = "$.paths['/api/v1/users/me'].get";
        String schemas = "$.components.schemas.";
        client.get().uri("/v3/api-docs")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath(login + ".requestBody.content['application/json'].schema['$ref']")
                        .isEqualTo("#/components/schemas/LoginRequest")
                .jsonPath(login + ".responses['200'].content['application/json'].schema['$ref']")
                        .isEqualTo("#/components/schemas/AccessTokenResponse")
                .jsonPath(login + ".responses['200'].headers['Cache-Control'].schema.example").isEqualTo("no-store")
                .jsonPath(login + ".responses['401'].description").<String>value(description ->
                        assertThat(description).startsWith("INVALID_CREDENTIALS"))
                .jsonPath(register + ".requestBody.content['application/json'].schema['$ref']")
                        .isEqualTo("#/components/schemas/RegistrationRequest")
                .jsonPath(register + ".responses['201'].content['application/json'].schema['$ref']")
                        .isEqualTo("#/components/schemas/RegistrationResponse")
                .jsonPath(register + ".responses['409'].description").<String>value(description ->
                        assertThat(description).startsWith("DUPLICATE_EMAIL"))
                // The account of the token: no parameters, the document's Bearer requirement, 401 without it.
                .jsonPath(me + ".parameters").doesNotExist()
                .jsonPath(me + ".security").doesNotExist()
                .jsonPath(me + ".responses['200'].content['application/json'].schema['$ref']")
                        .isEqualTo("#/components/schemas/UserResponse")
                // Request schemas as clients may send them: an empty email or password is never valid.
                .jsonPath(schemas + "LoginRequest.required").isEqualTo(List.of("email", "password"))
                .jsonPath(schemas + "LoginRequest.properties.email.minLength").isEqualTo(1)
                .jsonPath(schemas + "LoginRequest.properties.email.maxLength").isEqualTo(254)
                .jsonPath(schemas + "LoginRequest.properties.password.minLength").isEqualTo(1)
                .jsonPath(schemas + "LoginRequest.properties.password.maxLength").isEqualTo(128)
                .jsonPath(schemas + "LoginRequest.properties.password.format").isEqualTo("password")
                .jsonPath(schemas + "RegistrationRequest.required").isEqualTo(List.of("email", "fullName", "password"))
                .jsonPath(schemas + "RegistrationRequest.properties.email.minLength").isEqualTo(1)
                .jsonPath(schemas + "RegistrationRequest.properties.email.format").isEqualTo("email")
                .jsonPath(schemas + "RegistrationRequest.properties.password.minLength").isEqualTo(1)
                .jsonPath(schemas + "RegistrationRequest.properties.password.maxLength").isEqualTo(72)
                .jsonPath(schemas + "RegistrationRequest.properties.password.format").isEqualTo("password")
                .jsonPath(schemas + "RegistrationRequest.properties.fullName.minLength").isEqualTo(1)
                .jsonPath(schemas + "RegistrationRequest.properties.fullName.maxLength").isEqualTo(100)
                // Responses: the token as an OAuth 2.0 token response, accounts without any secret.
                .jsonPath(schemas + "AccessTokenResponse.properties.tokenType.example").isEqualTo("Bearer")
                .jsonPath(schemas + "AccessTokenResponse.properties.expiresIn.type").isEqualTo("integer")
                .jsonPath(schemas + "UserResponse.properties.role.enum").isEqualTo(List.of("STUDENT", "ADMIN"))
                .jsonPath(schemas + "UserResponse.properties.passwordHash").doesNotExist()
                .jsonPath(schemas + "UserResponse.properties.enabled").doesNotExist();
    }

    /** The documented problem schema against real problem documents: a 400, a 401 and a 404. */
    @Test
    void theProblemSchemaDescribesTheProblemDocumentsTheApiSends() {
        Map<String, Object> schema = map(map(map(apiDocs().get("components")).get("schemas")).get("Problem"));
        @SuppressWarnings("unchecked")
        List<String> required = (List<String>) schema.get("required");
        Map<String, Object> properties = map(schema.get("properties"));
        assertThat(required).containsExactlyInAnyOrder("type", "title", "status", "detail", "code", "timestamp");
        assertThat(map(properties.get("type"))).containsEntry("format", "uri-reference");
        assertThat(map(properties.get("instance"))).containsEntry("format", "uri-reference");

        List<String> problems = new ArrayList<>();
        problems.add(client.post().uri("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON).body("{\"email\": \"\"}")
                .exchange().expectStatus().isBadRequest().expectBody(String.class).returnResult().getResponseBody());
        problems.add(client.get().uri("/api/v1/users/me")
                .exchange().expectStatus().isUnauthorized().expectBody(String.class).returnResult().getResponseBody());
        problems.add(client.get().uri("/api/v1/no-such-endpoint").header(HttpHeaders.AUTHORIZATION, bearer(Role.STUDENT))
                .exchange().expectStatus().isNotFound().expectBody(String.class).returnResult().getResponseBody());

        assertThat(problems).allSatisfy(problem -> {
            Map<String, Object> members = map(JSON.readValue(problem, Map.class));
            assertThat(members).containsKeys(required.toArray(String[]::new));
            assertThat(properties.keySet()).as("every member is documented").containsAll(members.keySet());
        });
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
                .jsonPath(search + ".responses['200'].content['application/json'].schema['$ref']")
                        .isEqualTo("#/components/schemas/PageResponseRoomSummaryResponse")
                .jsonPath(search + ".responses['400'].content" + problem).isEqualTo("#/components/schemas/Problem")
                .jsonPath(search + ".responses['401'].content" + problem).isEqualTo("#/components/schemas/Problem")
                .jsonPath(room + ".responses['200'].content['application/json'].schema['$ref']").isEqualTo("#/components/schemas/RoomDetailsResponse")
                .jsonPath(room + ".responses['404'].content" + problem).isEqualTo("#/components/schemas/Problem")
                .jsonPath(seats + ".responses['200'].content['application/json'].schema.items['$ref']").isEqualTo("#/components/schemas/SeatResponse")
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
                .jsonPath(rooms + ".get.responses['200'].content['application/json'].schema['$ref']")
                        .isEqualTo("#/components/schemas/PageResponseAdminRoomSummaryResponse")
                .jsonPath(rooms + ".post" + json).isEqualTo("#/components/schemas/CreateRoomRequest")
                .jsonPath(rooms + ".post.responses['201'].content['application/json'].schema['$ref']")
                        .isEqualTo("#/components/schemas/AdminRoomDetailsResponse")
                .jsonPath(rooms + ".post.responses['409'].content" + problem).isEqualTo(problemSchema)
                .jsonPath(room + ".patch" + json).isEqualTo("#/components/schemas/UpdateRoomRequest")
                .jsonPath(room + ".patch.responses['409'].content" + problem).isEqualTo(problemSchema)
                .jsonPath(status + json).isEqualTo("#/components/schemas/UpdateRoomStatusRequest")
                .jsonPath(seats + json).isEqualTo("#/components/schemas/CreateSeatsRequest")
                .jsonPath(seats + ".responses['201'].content['application/json'].schema.items['$ref']")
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
    void openApiDocumentDescribesTheReservationApi() {
        String book = "$.paths['/api/v1/reservations'].post";
        String mine = "$.paths['/api/v1/reservations/my'].get";
        String cancel = "$.paths['/api/v1/reservations/{id}'].delete";
        String checkIn = "$.paths['/api/v1/reservations/{id}/check-in'].post";
        String adminCancel = "$.paths['/api/v1/admin/reservations/{id}'].delete";
        String availability = "$.paths['/api/v1/rooms/{id}/availability'].get";
        String problem = "['application/problem+json'].schema['$ref']";
        String schemas = "$.components.schemas.";
        String problemSchema = "#/components/schemas/Problem";
        client.get().uri("/v3/api-docs")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                // Booking: the body, the answer, the Location header, and every error, the 503 included.
                .jsonPath(book + ".security").doesNotExist()
                .jsonPath(book + ".requestBody.content['application/json'].schema['$ref']")
                        .isEqualTo("#/components/schemas/CreateReservationRequest")
                .jsonPath(book + ".responses['201'].content['application/json'].schema['$ref']")
                        .isEqualTo("#/components/schemas/ReservationResponse")
                .jsonPath(book + ".responses['201'].headers.Location").exists()
                .jsonPath(book + ".responses['404'].content" + problem).isEqualTo(problemSchema)
                .jsonPath(book + ".responses['409'].description").<String>value(description ->
                        assertThat(description).contains("SEAT_ALREADY_RESERVED", "OVERLAPPING_RESERVATION",
                                "RESERVATION_LIMIT_REACHED"))
                .jsonPath(book + ".responses['503'].content" + problem).isEqualTo(problemSchema)
                .jsonPath(book + ".responses['503'].headers['Retry-After']").exists()
                // The caller's list and cancellation.
                .jsonPath(mine + ".parameters[?(@.name == 'status')].schema.items.enum")
                        .isEqualTo(List.of(List.of("CONFIRMED", "CHECKED_IN", "COMPLETED", "CANCELLED", "NO_SHOW")))
                .jsonPath(mine + ".parameters[?(@.name == 'sort')].schema.pattern").isEqualTo("(startTime|createdAt)(,(asc|desc))?")
                .jsonPath(mine + ".parameters[?(@.name == 'sort')].schema.default").isEqualTo("startTime,desc")
                .jsonPath(mine + ".parameters[?(@.name == 'size')].schema.maximum").isEqualTo(50)
                .jsonPath(mine + ".parameters[?(@.name == 'from')].schema.format").isEqualTo(List.of("date-time"))
                .jsonPath(mine + ".responses['200'].content['application/json'].schema['$ref']")
                        .isEqualTo("#/components/schemas/PageResponseReservationResponse")
                .jsonPath(cancel + ".responses['200'].content['application/json'].schema['$ref']")
                        .isEqualTo("#/components/schemas/ReservationResponse")
                .jsonPath(cancel + ".responses['409'].description").<String>value(description ->
                        assertThat(description).contains("RESERVATION_NOT_CANCELLABLE", "CANCELLATION_DEADLINE_PASSED"))
                // Check-in: no body, the reservation back with its new version, and every conflict named.
                .jsonPath(checkIn + ".requestBody").doesNotExist()
                .jsonPath(checkIn + ".responses['200'].content['application/json'].schema['$ref']")
                        .isEqualTo("#/components/schemas/ReservationResponse")
                .jsonPath(checkIn + ".responses['404'].content" + problem).isEqualTo(problemSchema)
                .jsonPath(checkIn + ".responses['409'].description").<String>value(description ->
                        assertThat(description).contains("CHECK_IN_TOO_EARLY", "CHECK_IN_TOO_LATE",
                                "INVALID_STATUS_TRANSITION", "OPTIMISTIC_LOCK_CONFLICT"))
                // Administrators.
                .jsonPath(adminCancel + ".parameters[?(@.name == 'reason')].schema.maxLength").isEqualTo(List.of(255))
                .jsonPath(adminCancel + ".responses['403'].content" + problem).isEqualTo(problemSchema)
                .jsonPath(adminCancel + ".responses['200'].content['application/json'].schema['$ref']")
                        .isEqualTo("#/components/schemas/AdminReservationResponse")
                // Availability: both times required.
                .jsonPath(availability + ".parameters[?(@.name == 'startTime')].required").isEqualTo(List.of(true))
                .jsonPath(availability + ".parameters[?(@.name == 'endTime')].required").isEqualTo(List.of(true))
                .jsonPath(availability + ".responses['200'].content['application/json'].schema['$ref']")
                        .isEqualTo("#/components/schemas/RoomAvailabilityResponse")
                // Request and response documents: what clients may send, and nothing internal.
                .jsonPath(schemas + "CreateReservationRequest.required").isEqualTo(List.of("endTime", "seatId", "startTime"))
                .jsonPath(schemas + "CreateReservationRequest.properties.startTime.format").isEqualTo("date-time")
                .jsonPath(schemas + "CreateReservationRequest.properties.userId").doesNotExist()
                .jsonPath(schemas + "ReservationResponse.properties.status.enum")
                        .isEqualTo(List.of("CONFIRMED", "CHECKED_IN", "COMPLETED", "CANCELLED", "NO_SHOW"))
                .jsonPath(schemas + "ReservationResponse.properties.cancelledBy.enum").isEqualTo(List.of("OWNER", "ADMINISTRATOR"))
                .jsonPath(schemas + "ReservationResponse.properties.room['$ref']").isEqualTo("#/components/schemas/ReservedRoom")
                .jsonPath(schemas + "ReservationResponse.properties.userId").doesNotExist()
                .jsonPath(schemas + "ReservationResponse.properties.version.type").isEqualTo("integer")
                .jsonPath(schemas + "AdminReservationResponse.properties.version.type").isEqualTo("integer")
                .jsonPath(schemas + "AdminReservationResponse.properties.owner['$ref']")
                        .isEqualTo("#/components/schemas/ReservationOwner")
                .jsonPath(schemas + "ReservationOwner.properties.email").exists()
                .jsonPath(schemas + "ReservationOwner.properties.passwordHash").doesNotExist()
                .jsonPath(schemas + "RoomAvailabilityResponse.properties.availableSeats.items['$ref']")
                        .isEqualTo("#/components/schemas/AvailableSeatResponse");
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

    /** One operation of the OpenAPI document, such as {@code GET /api/v1/rooms}, with its specification. */
    private record Operation(String method, String path, Map<String, Object> spec) {

        String key() {
            return method + " " + path;
        }

        List<Map<String, Object>> parameters() {
            return spec.containsKey("parameters") ? listOfMaps(spec.get("parameters")) : List.of();
        }
    }

    private Map<String, Object> apiDocs() {
        String document = client.get().uri("/v3/api-docs").exchange().expectStatus().isOk()
                .expectBody(String.class).returnResult().getResponseBody();
        return map(JSON.readValue(document, Map.class));
    }

    private static List<Operation> operations(Map<String, Object> docs) {
        List<Operation> operations = new ArrayList<>();
        map(docs.get("paths")).forEach((path, methods) -> map(methods).forEach((method, spec) ->
                operations.add(new Operation(method.toUpperCase(Locale.ROOT), path, map(spec)))));
        return operations;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object json) {
        assertThat(json).isInstanceOf(Map.class);
        return (Map<String, Object>) json;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> listOfMaps(Object json) {
        assertThat(json).isInstanceOf(List.class);
        return (List<Map<String, Object>>) json;
    }

    /**
     * An Authorization header for a new fixture account with this role. The account must exist:
     * every request is authorized with its account as stored in the database.
     */
    private String bearer(Role role) {
        return "Bearer " + tokens.issue(testUsers.withRole(role).id(), role).value();
    }
}
