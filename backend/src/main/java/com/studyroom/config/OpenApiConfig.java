package com.studyroom.config;

import com.studyroom.common.web.ProblemSchema;
import com.studyroom.security.CurrentUser;
import io.swagger.v3.core.converter.AnnotatedType;
import io.swagger.v3.core.converter.ModelConverter;
import io.swagger.v3.core.converter.ModelConverterContext;
import io.swagger.v3.core.util.Json;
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
import jakarta.validation.constraints.NotBlank;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Iterator;
import java.util.List;
import org.springdoc.core.utils.SpringDocUtils;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Metadata for the generated OpenAPI document served at {@code /v3/api-docs} and rendered by
 * Swagger UI at {@code /swagger-ui.html}. Both are off unless a profile enables them, as the dev
 * profile does.
 *
 * <ul>
 *   <li><strong>Authentication.</strong> The document declares Bearer JWT authentication and
 *       requires it for every operation, so Swagger UI's "Authorize" button takes an access token
 *       and sends it with every request. Public operations, such as login, opt out with
 *       {@code @SecurityRequirements}.</li>
 *   <li><strong>Errors.</strong> It defines the {@link ProblemSchema problem schema}: the RFC 9457
 *       document every error response carries, which operations reference for their error
 *       responses.</li>
 *   <li><strong>The caller isn't a parameter.</strong> A controller method learns who is calling
 *       from a {@link CurrentUser} argument, which the access token supplies. Left to itself,
 *       springdoc would document it as a required query parameter that clients would have to send.
 *       Every {@code CurrentUser} parameter is left out of the document instead.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
public class OpenApiConfig {

    static final String API_TITLE = "Study Room Reservation API";
    static final String BEARER_SCHEME = "bearerAuth";

    static {
        // springdoc's global configuration, as its documentation prescribes: argument types the
        // server supplies (like HttpServletRequest) and no client ever sends.
        SpringDocUtils.getConfig().addRequestWrapperToIgnore(CurrentUser.class);
    }

    @Bean
    OpenAPI studyRoomOpenApi() {
        return new OpenAPI()
                .info(new Info()
                        .title(API_TITLE)
                        .version("v1")
                        .description("""
                                REST API for browsing university library study rooms and reserving seats.

                                Log in with `POST /api/v1/auth/login`, then choose "Authorize" and paste \
                                the `accessToken` (without the word Bearer). Every operation except \
                                registration and login needs it. Errors are RFC 9457 problem documents \
                                (`application/problem+json`): switch on their `code`."""))
                .components(new Components()
                        .addSecuritySchemes(BEARER_SCHEME, new SecurityScheme()
                                .type(SecurityScheme.Type.HTTP)
                                .scheme("bearer")
                                .bearerFormat("JWT")
                                .description("An access token from POST /api/v1/auth/login"))
                        .addSchemas(ProblemSchema.NAME, problemSchema()))
                .addSecurityItem(new SecurityRequirement().addList(BEARER_SCHEME));
    }

    /** Documents {@code @NotBlank} text as never empty (see {@link NotBlankTextIsNeverEmpty}). */
    @Bean
    ModelConverter notBlankTextIsNeverEmpty() {
        return new NotBlankTextIsNeverEmpty();
    }

    /**
     * Restores {@code minLength: 1} for the {@code @NotBlank} text of request and response records.
     * swagger-core documents {@code @NotBlank} alone that way, but a {@code @Size} on the same
     * property then overwrites the minimum with its own, so {@code @NotBlank @Size(max = 254)} would
     * advertise that an empty string is acceptable.
     *
     * <p>It has to run after swagger-core has applied the Bean Validation annotations, which happens
     * when a record's properties are resolved; a springdoc {@code PropertyCustomizer} runs too early.
     * So it wraps the resolution of each record type and adjusts the finished model. springdoc
     * registers every {@code ModelConverter} bean in front of swagger-core's own resolver.
     */
    static final class NotBlankTextIsNeverEmpty implements ModelConverter {

        @Override
        public Schema resolve(AnnotatedType type, ModelConverterContext context, Iterator<ModelConverter> chain) {
            Schema<?> resolved = chain.hasNext() ? chain.next().resolve(type, context, chain) : null;
            if (resolved == null || type.getType() == null) {
                return resolved;
            }
            Class<?> javaType = Json.mapper().constructType(type.getType()).getRawClass();
            if (!javaType.isRecord()) {
                return resolved;
            }
            // A record resolves to a reference; its model is among the context's defined models.
            Schema<?> model = resolved.get$ref() == null
                    ? resolved
                    : context.getDefinedModels().get(resolved.get$ref().substring(resolved.get$ref().lastIndexOf('/') + 1));
            if (model != null && model.getProperties() != null) {
                for (Field field : javaType.getDeclaredFields()) {
                    Schema<?> property = model.getProperties().get(field.getName());
                    if (property != null && !Modifier.isStatic(field.getModifiers()) && field.isAnnotationPresent(NotBlank.class)
                            && (property.getMinLength() == null || property.getMinLength() < 1)) {
                        property.setMinLength(1);
                    }
                }
            }
            return resolved;
        }
    }

    /** The members {@code GlobalExceptionHandler} and the security handlers write, and nothing else. */
    private static Schema<?> problemSchema() {
        Schema<?> fieldError = new ObjectSchema()
                .addProperty("field", new StringSchema().example("size"))
                .addProperty("message", new StringSchema().example("must be less than or equal to 50"));
        Schema<?> problem = new ObjectSchema()
                .description("An RFC 9457 problem document, served as application/problem+json")
                .addProperty("type", new StringSchema().format("uri-reference")
                        .description("Always about:blank: the status and the code describe the problem").example("about:blank"))
                .addProperty("title", new StringSchema().description("The HTTP status's reason phrase").example("Not Found"))
                .addProperty("status", new IntegerSchema().description("The HTTP status").example(404))
                .addProperty("detail", new StringSchema().description("A sentence for the client, never internals")
                        .example("Room 42 was not found."))
                .addProperty("instance", new StringSchema().format("uri-reference")
                        .description("The request path, without the query string").example("/api/v1/rooms/42"))
                .addProperty("code", new StringSchema().description("A stable, machine-readable error code")
                        .example("RESOURCE_NOT_FOUND"))
                .addProperty("timestamp", new StringSchema().format("date-time").example("2026-11-11T15:30:00.123Z"))
                .addProperty("fieldErrors", new ArraySchema().items(fieldError)
                        .description("Only in VALIDATION_FAILED problems: every invalid field or parameter, sorted"));
        problem.setRequired(List.of("type", "title", "status", "detail", "code", "timestamp"));
        return problem;
    }
}
