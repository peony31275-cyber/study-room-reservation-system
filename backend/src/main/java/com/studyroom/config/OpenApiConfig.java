package com.studyroom.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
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
                .components(new Components().addSecuritySchemes(BEARER_SCHEME, new SecurityScheme()
                        .type(SecurityScheme.Type.HTTP)
                        .scheme("bearer")
                        .bearerFormat("JWT")
                        .description("An access token from POST /api/v1/auth/login")))
                .addSecurityItem(new SecurityRequirement().addList(BEARER_SCHEME));
    }
}
