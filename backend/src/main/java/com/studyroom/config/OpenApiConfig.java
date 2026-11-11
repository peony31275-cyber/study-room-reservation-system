package com.studyroom.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Metadata for the generated OpenAPI document served at {@code /v3/api-docs} and rendered by
 * Swagger UI at {@code /swagger-ui.html}.
 */
@Configuration(proxyBeanMethods = false)
public class OpenApiConfig {

    static final String API_TITLE = "Study Room Reservation API";

    @Bean
    OpenAPI studyRoomOpenApi() {
        return new OpenAPI().info(new Info()
                .title(API_TITLE)
                .version("v1")
                .description("REST API for browsing university library study rooms and reserving seats."));
    }
}
