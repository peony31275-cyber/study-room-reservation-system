package com.studyroom.config;

import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.auditing.DateTimeProvider;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;

/**
 * Enables Spring Data JPA auditing ({@code @CreatedDate}, {@code @LastModifiedDate}) and feeds it
 * from the injected {@link Clock}.
 *
 * <p>This lives in its own configuration class, not on the application class, so that web-layer
 * test slices can start without JPA.
 */
@Configuration(proxyBeanMethods = false)
@EnableJpaAuditing(dateTimeProviderRef = "auditingDateTimeProvider")
public class JpaAuditingConfig {

    /**
     * Audit timestamps are truncated to microseconds, the precision PostgreSQL stores for
     * {@code timestamptz}. The value held in memory therefore equals the value read back later.
     */
    @Bean
    DateTimeProvider auditingDateTimeProvider(Clock clock) {
        return () -> Optional.of(clock.instant().truncatedTo(ChronoUnit.MICROS));
    }
}
