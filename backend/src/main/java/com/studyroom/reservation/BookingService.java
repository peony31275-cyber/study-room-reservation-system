package com.studyroom.reservation;

import com.studyroom.security.CurrentUser;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.stereotype.Service;

/**
 * Books seats for the caller, retrying a booking whose transaction PostgreSQL aborted for a
 * transient reason.
 *
 * <p>Deliberately <strong>not</strong> {@code @Transactional}. Each attempt is a call to
 * {@link BookingAttempt#book}, whose own transaction is committed or completely rolled back before
 * the call returns. A retry therefore always starts a new transaction, never continuing one that
 * PostgreSQL has aborted ({@link TransientFailureRetry}).
 *
 * <ul>
 *   <li>Retried, at most {@code studyroom.booking.retry.max-attempts} attempts in all: a deadlock
 *       ({@code 40P01}) or a serialization failure ({@code 40001}). After the last one, 503
 *       {@code TEMPORARILY_UNAVAILABLE}: nothing was saved, and the booking wasn't decided either
 *       way.</li>
 *   <li>Never retried: everything else. A broken rule (400), a missing seat (404), a taken seat or
 *       an overlap (409, decided by the exclusion constraints), a full quota (409), a lock waited for
 *       longer than {@code studyroom.booking.lock-timeout} (503 {@code TEMPORARILY_UNAVAILABLE}), no
 *       free database connection (503 {@code SERVER_BUSY}).</li>
 * </ul>
 */
@Service
class BookingService {

    private final BookingAttempt attempt;
    private final TransientFailureRetry retry;

    BookingService(BookingAttempt attempt, BookingPolicy policy, MeterRegistry meters) {
        this.attempt = attempt;
        this.retry = new TransientFailureRetry("Booking", policy.retry(), Thread::sleep,
                () -> ThreadLocalRandom.current().nextDouble(), meters);
    }

    /** Books the request's seat for the caller, whoever the request might claim to be: the token decides. */
    public ReservationResponse book(CreateReservationRequest request, CurrentUser caller) {
        Instant start = request.startTime().toInstant();
        Instant end = request.endTime().toInstant();
        return retry.run(() -> attempt.book(caller.id(), request.seatId(), start, end));
    }
}
