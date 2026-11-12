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
 * The booking tests' context: the complete application on a random port, against a PostgreSQL
 * container of its own, with a {@link MutableClock} in place of the system clock everywhere (tokens,
 * auditing, booking rules), fixture accounts ({@link TestUsers}), the booking catalog
 * ({@link BookingFixture}) and the SQL recorder ({@link SqlStatementRecorder}).
 *
 * <p>Every class with this annotation has the same configuration, so they share one cached context
 * and one container, which no other kind of test uses: {@link BookingFixture#reset()} may delete
 * every room and reservation in it.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, TestClockConfiguration.class, TestUsers.class, BookingFixture.class,
        SqlStatementRecorder.Registration.class})
public @interface BookingApiTest {
}
