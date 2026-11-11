package com.studyroom.support;

import com.studyroom.config.JpaAuditingConfig;
import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;

/**
 * A Spring Data JPA test slice against a real PostgreSQL container.
 *
 * <ul>
 *   <li>Flyway migrates the container's database, and Hibernate validates its mappings against it.</li>
 *   <li>JPA auditing reads a {@link MutableClock}, so tests control timestamps.</li>
 *   <li>Each test runs in a transaction that is rolled back afterwards.</li>
 *   <li>The datasource is never replaced by an embedded database.</li>
 * </ul>
 *
 * <p>All test classes with this annotation share one Spring context, and therefore one container.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({TestcontainersConfiguration.class, TestClockConfiguration.class, JpaAuditingConfig.class})
public @interface PostgresJpaTest {
}
