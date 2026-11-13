package com.studyroom.support;

import com.studyroom.security.TokenService;
import com.studyroom.support.ApiClient.Reply;
import com.studyroom.user.TestUsers.TestUser;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;

/**
 * The booking API over real HTTP, for the booking tests: each request carries a token issued at the
 * test clock's current time for a committed fixture account, as a fresh login would. Thread-safe.
 */
public final class BookingApi {

    public static final String RESERVATIONS = "/api/v1/reservations";
    public static final String MY_RESERVATIONS = RESERVATIONS + "/my";
    public static final String ADMIN_RESERVATIONS = "/api/v1/admin/reservations";

    private final ApiClient api;
    private final TokenService tokens;
    private final BookingFixture fixture;

    public BookingApi(int port, TokenService tokens, BookingFixture fixture) {
        this.api = new ApiClient(port);
        this.tokens = tokens;
        this.fixture = fixture;
    }

    public ApiClient client() {
        return api;
    }

    /** A token issued now, by the test clock. */
    public String token(TestUser user) {
        return ApiClient.tokenFor(tokens, user);
    }

    /** {@code POST /api/v1/reservations}, the times with the library's offset. */
    public Reply book(TestUser user, long seatId, Instant start, Instant end) {
        return api.post(RESERVATIONS, token(user),
                Map.of("seatId", seatId, "startTime", fixture.iso(start), "endTime", fixture.iso(end)));
    }

    /** Books and returns the new reservation's id, asserting the 201. */
    public long booked(TestUser user, long seatId, Instant start, Instant end) {
        return book(user, seatId, start, end).expect(201).read("$.id", Long.class);
    }

    public Reply cancel(TestUser user, long reservationId) {
        return api.delete(RESERVATIONS + "/" + reservationId, token(user));
    }

    /** {@code POST /api/v1/reservations/{id}/check-in}, without a body. */
    public Reply checkIn(TestUser user, long reservationId) {
        return api.post(RESERVATIONS + "/" + reservationId + "/check-in", token(user), null);
    }

    public Reply adminCancel(TestUser admin, long reservationId, String reason) {
        String query = reason == null ? "" : "?reason=" + encode(reason);
        return api.delete(ADMIN_RESERVATIONS + "/" + reservationId + query, token(admin));
    }

    public Reply get(TestUser user, String path) {
        return api.get(path, token(user));
    }

    /** {@code GET /api/v1/rooms/{id}/availability}, the times encoded for a query string. */
    public Reply availability(TestUser user, long roomId, Instant start, Instant end) {
        return api.get("/api/v1/rooms/" + roomId + "/availability?startTime=" + encode(fixture.iso(start))
                + "&endTime=" + encode(fixture.iso(end)), token(user));
    }

    public Reply deactivateRoom(TestUser admin, long roomId, long version) {
        return api.patch("/api/v1/admin/rooms/" + roomId + "/status", token(admin), Map.of("active", false, "version", version));
    }

    public Reply retireSeat(TestUser admin, long seatId, long version) {
        return api.patch("/api/v1/admin/seats/" + seatId, token(admin), Map.of("active", false, "version", version));
    }

    public static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
