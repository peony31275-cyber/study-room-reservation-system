package com.studyroom.config;

import com.studyroom.common.web.ProblemSchema;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.ArraySchema;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Metadata for the generated OpenAPI document served at {@code /v3/api-docs} and rendered by
 * Swagger UI at {@code /swagger-ui.html}. Both are off unless a profile enables them, as the dev
 * profile does.
 *
 * <p>The document declares Bearer JWT authentication and requires it for every operation. Public
 * operations, such as login, opt out with {@code @SecurityRequirements}.
 *
 * <p>It also defines the {@link ProblemSchema problem schema}: the RFC 9457 document every error
 * response carries, which operations reference for their error responses.
 */
@Configuration(proxyBeanMethods = false)
public class OpenApiConfig {

    static final String API_TITLE = "Study Room Reservation API";
    static final String BEARER_SCHEME = "bearerAuth";

    @Bean
    OpenAPI studyRoomOpenApi() {
        return new OpenAPI()
                .info(new Info()
                        .title(API_TITLE)
                        .version("v1")
                        .description("REST API for browsing university library study rooms and reserving seats."))
                .components(new Components()
                        .addSecuritySchemes(BEARER_SCHEME, new SecurityScheme()
                                .type(SecurityScheme.Type.HTTP)
                                .scheme("bearer")
                                .bearerFormat("JWT")
                                .description("An access token from POST /api/v1/auth/login"))
                        .addSchemas(ProblemSchema.NAME, problemSchema()))
                .addSecurityItem(new SecurityRequirement().addList(BEARER_SCHEME));
    }

    /** The members {@code GlobalExceptionHandler} and the security handlers write, and nothing else. */
    private static Schema<?> problemSchema() {
        Schema<?> fieldError = new ObjectSchema()
                .addProperty("field", new StringSchema().example("size"))
                .addProperty("message", new StringSchema().example("must be less than or equal to 50"));
        return new ObjectSchema()
                .description("An RFC 9457 problem document, served as application/problem+json")
                .addProperty("type", new StringSchema().example("about:blank"))
                .addProperty("title", new StringSchema().description("The HTTP status's reason phrase").example("Not Found"))
                .addProperty("status", new IntegerSchema().example(404))
                .addProperty("detail", new StringSchema().description("A sentence for the client, never internals")
                        .example("Room 42 was not found."))
                .addProperty("instance", new StringSchema().description("The request path").example("/api/v1/rooms/42"))
                .addProperty("code", new StringSchema().description("A stable, machine-readable error code")
                        .example("RESOURCE_NOT_FOUND"))
                .addProperty("timestamp", new StringSchema().format("date-time").example("2026-11-11T15:30:00.123Z"))
                .addProperty("fieldErrors", new ArraySchema().items(fieldError)
                        .description("Only in VALIDATION_FAILED problems: every invalid field or parameter, sorted"));
    }
}
