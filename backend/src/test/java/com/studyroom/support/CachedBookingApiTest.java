package com.studyroom.support;

import com.studyroom.user.TestUsers;
import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/**
 * {@link BookingApiTest}'s context with the availability cache switched on, against a Redis
 * container of its own ({@link RedisContainerConfiguration}) besides its PostgreSQL container: the
 * complete application on a random port, the {@link MutableClock}, the fixture accounts, the booking
 * catalog and the SQL recorder.
 *
 * <p>Every class with this annotation shares one cached context and its two containers. Redis keeps
 * what earlier tests cached; since {@link BookingFixture#reset()} creates its rooms with new ids each
 * time, an earlier test's entries never belong to a later test's rooms.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "studyroom.cache.enabled=true")
@Import({TestcontainersConfiguration.class, RedisContainerConfiguration.class, TestClockConfiguration.class, TestUsers.class,
        BookingFixture.class, SqlStatementRecorder.Registration.class})
public @interface CachedBookingApiTest {
}
