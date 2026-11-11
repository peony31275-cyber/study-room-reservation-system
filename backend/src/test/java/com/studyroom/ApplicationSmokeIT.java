package com.studyroom;

import static org.assertj.core.api.Assertions.assertThat;

import com.studyroom.support.TestcontainersConfiguration;
import java.net.http.HttpClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class ApplicationSmokeIT {

    @LocalServerPort
    private int port;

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
        client.get().uri(endpointPath)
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
}
