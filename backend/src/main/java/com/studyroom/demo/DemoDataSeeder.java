package com.studyroom.demo;

import com.studyroom.auth.PasswordPolicy;
import com.studyroom.demo.DemoCatalog.DemoAccount;
import com.studyroom.demo.DemoCatalog.DemoRoom;
import com.studyroom.demo.DemoCatalog.DemoSeat;
import com.studyroom.room.Amenity;
import com.studyroom.room.Room;
import com.studyroom.room.Seat;
import com.studyroom.user.Role;
import com.studyroom.user.User;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Writes the {@link DemoCatalog demo dataset} into the database at startup, for local development
 * only.
 *
 * <p><strong>When it runs.</strong> It exists only when the {@code dev} profile is active <em>and</em>
 * {@code app.demo.seed-enabled=true}, which defaults to false. Neither alone is enough, so no other
 * environment can seed by accident: a configuration that set the flag without the {@code dev}
 * profile would still have no seeder.
 *
 * <p><strong>Idempotent and conservative.</strong> Every write is an
 * {@code INSERT ... ON CONFLICT DO NOTHING} on a unique key, the room code or the email.
 * PostgreSQL decides atomically what's missing, even when two instances seed at once. There's no
 * UPDATE or DELETE here, so an existing row is never changed: not a room, a seat, an account or a
 * password. An existing account is never promoted. A demo room whose code is taken is skipped with
 * its seats and amenities. Existing records that differ from the demo definition are reported as
 * warnings and left as they are.
 *
 * <p><strong>Transactions.</strong> Each room is written in one transaction together with its
 * amenities and seats, so a room never exists without its seats. Each account is a single
 * statement. A password is hashed before that, outside any transaction, and only for an account
 * that's actually missing. If a run fails, what it wrote is complete; running again adds the rest.
 *
 * <p><strong>Why SQL rather than the repositories.</strong> The repositories are package-private to
 * their modules, and the user module deliberately offers no public way to create an administrator.
 * Like a migration, the seeder writes through the database's own constraints, using the entities'
 * normalization rules for codes, labels and emails. {@code DemoDataSeederIT} shows that the rows
 * load through the JPA mappings and work for login and authorization.
 */
@Component
@Profile("dev")
@ConditionalOnBooleanProperty("app.demo.seed-enabled")
class DemoDataSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DemoDataSeeder.class);

    private static final String INSERT_ROOM = """
            INSERT INTO room (code, name, floor, room_type, description, opens_at, closes_at, active,
                              created_at, updated_at, version)
            VALUES (:code, :name, :floor, :type, :description, :opensAt, :closesAt, TRUE, :now, :now, 0)
            ON CONFLICT (code) DO NOTHING
            RETURNING id
            """;
    private static final String INSERT_AMENITY = "INSERT INTO room_amenity (room_id, amenity) VALUES (:roomId, :amenity)";
    private static final String INSERT_SEAT = """
            INSERT INTO seat (room_id, label, has_power_outlet, near_window, active, created_at, updated_at, version)
            VALUES (:roomId, :label, :powerOutlet, :nearWindow, TRUE, :now, :now, 0)
            """;
    private static final String EXISTING_ROOM = """
            SELECT r.room_type, count(s.id) AS seats
            FROM room r LEFT JOIN seat s ON s.room_id = r.id
            WHERE r.code = :code
            GROUP BY r.id, r.room_type
            """;
    private static final String EXISTING_ROLE = "SELECT role FROM app_user WHERE email = :email";
    private static final String INSERT_ACCOUNT = """
            INSERT INTO app_user (email, password_hash, full_name, role, enabled, created_at, updated_at)
            VALUES (:email, :passwordHash, :fullName, :role, TRUE, :now, :now)
            ON CONFLICT (email) DO NOTHING
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final PasswordEncoder passwordEncoder;
    private final Clock clock;
    private final String demoPassword;

    DemoDataSeeder(NamedParameterJdbcTemplate jdbc, PlatformTransactionManager transactionManager,
            PasswordEncoder passwordEncoder, Clock clock, @Value("${app.demo.password:}") String demoPassword) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
        this.passwordEncoder = passwordEncoder;
        this.clock = clock;
        this.demoPassword = requireUsable(demoPassword);
    }

    @Override
    public void run(ApplicationArguments arguments) {
        SeedReport report = seed();
        log.info("Demo data: {} of {} rooms created with {} seats ({} already present); {} of {} accounts created ({} already present)",
                report.roomsCreated(), DemoCatalog.ROOMS.size(), report.seatsCreated(), report.roomsAlreadyPresent(),
                report.accountsCreated(), DemoCatalog.ACCOUNTS.size(), report.accountsAlreadyPresent());
    }

    /** Writes whatever part of the demo catalog is missing. Safe to run any number of times. */
    SeedReport seed() {
        List<String> conflicts = new ArrayList<>();
        int roomsCreated = 0;
        int seatsCreated = 0;
        for (DemoRoom room : DemoCatalog.ROOMS) {
            Outcome outcome = createRoom(room);
            if (outcome.created()) {
                roomsCreated++;
                seatsCreated += room.seats().size();
            }
            outcome.conflict().ifPresent(conflicts::add);
        }
        int accountsCreated = 0;
        for (DemoAccount account : DemoCatalog.ACCOUNTS) {
            Outcome outcome = createAccount(account);
            if (outcome.created()) {
                accountsCreated++;
            }
            outcome.conflict().ifPresent(conflicts::add);
        }
        conflicts.forEach(conflict -> log.warn("Demo data: {}", conflict));
        return new SeedReport(roomsCreated, DemoCatalog.ROOMS.size() - roomsCreated, seatsCreated,
                accountsCreated, DemoCatalog.ACCOUNTS.size() - accountsCreated, conflicts);
    }

    /** What happened to one demo record: created, already present, or present but different. */
    private record Outcome(boolean created, Optional<String> conflict) {

        static final Outcome CREATED = new Outcome(true, Optional.empty());
        static final Outcome PRESENT = new Outcome(false, Optional.empty());

        static Outcome conflict(String message) {
            return new Outcome(false, Optional.of(message));
        }
    }

    // ---- Rooms ----

    /** Writes the room with its amenities and seats in one transaction, unless its code is taken. */
    private Outcome createRoom(DemoRoom room) {
        OffsetDateTime now = now();
        Boolean created = transaction.execute(status -> {
            List<Long> ids = jdbc.queryForList(INSERT_ROOM, new MapSqlParameterSource()
                    .addValue("code", Room.normalizeCode(room.code()))
                    .addValue("name", room.name())
                    .addValue("floor", room.floor())
                    .addValue("type", room.type().name())
                    .addValue("description", room.description())
                    .addValue("opensAt", room.opensAt())
                    .addValue("closesAt", room.closesAt())
                    .addValue("now", now), Long.class);
            if (ids.isEmpty()) {
                return false;
            }
            long roomId = ids.getFirst();
            jdbc.batchUpdate(INSERT_AMENITY, room.amenities().stream()
                    .map(amenity -> amenityRow(roomId, amenity))
                    .toArray(SqlParameterSource[]::new));
            jdbc.batchUpdate(INSERT_SEAT, room.seats().stream()
                    .map(seat -> seatRow(roomId, seat, now))
                    .toArray(SqlParameterSource[]::new));
            return true;
        });
        return Boolean.TRUE.equals(created) ? Outcome.CREATED : existingRoom(room);
    }

    /** The room that already holds the demo code: present, or a conflict if it differs. */
    private Outcome existingRoom(DemoRoom room) {
        List<Map<String, Object>> existing = jdbc.queryForList(EXISTING_ROOM, Map.of("code", Room.normalizeCode(room.code())));
        if (existing.isEmpty()) {
            return Outcome.PRESENT;   // deleted again since the insert ran into it
        }
        String type = (String) existing.getFirst().get("room_type");
        long seats = ((Number) existing.getFirst().get("seats")).longValue();
        if (type.equals(room.type().name()) && seats == room.seats().size()) {
            return Outcome.PRESENT;
        }
        return Outcome.conflict("room " + room.code() + " already exists as a " + type + " room with " + seats
                + " seats, not the demo's " + room.type() + " room with " + room.seats().size() + ": left unchanged");
    }

    private static SqlParameterSource amenityRow(long roomId, Amenity amenity) {
        return new MapSqlParameterSource().addValue("roomId", roomId).addValue("amenity", amenity.name());
    }

    private static SqlParameterSource seatRow(long roomId, DemoSeat seat, OffsetDateTime now) {
        return new MapSqlParameterSource()
                .addValue("roomId", roomId)
                .addValue("label", Seat.normalizeLabel(seat.label()))
                .addValue("powerOutlet", seat.powerOutlet())
                .addValue("nearWindow", seat.nearWindow())
                .addValue("now", now);
    }

    // ---- Accounts ----

    /**
     * Writes the account if its email is free. An existing account is left exactly as it is, and
     * reported as a conflict when its role differs from the demo's.
     */
    private Outcome createAccount(DemoAccount account) {
        String email = User.normalizeEmail(account.email());
        if (roleOf(email).isEmpty()) {
            // Hashed only for an account that's missing, and outside any transaction: BCrypt is slow
            // on purpose. Every account gets its own salt.
            String passwordHash = passwordEncoder.encode(demoPassword);
            int inserted = jdbc.update(INSERT_ACCOUNT, new MapSqlParameterSource()
                    .addValue("email", email)
                    .addValue("passwordHash", passwordHash)
                    .addValue("fullName", account.fullName())
                    .addValue("role", account.role().name())
                    .addValue("now", now()));
            if (inserted == 1) {
                return Outcome.CREATED;
            }
            // Nothing inserted: another seeder, or a registration, took the email in the meantime.
        }
        Optional<Role> existing = roleOf(email);
        if (existing.isEmpty() || existing.get() == account.role()) {
            return Outcome.PRESENT;
        }
        return Outcome.conflict(differentRole(email, existing.get(), account.role()));
    }

    private Optional<Role> roleOf(String email) {
        return jdbc.queryForList(EXISTING_ROLE, Map.of("email", email), String.class).stream().findFirst().map(Role::valueOf);
    }

    private static String differentRole(String email, Role existing, Role demo) {
        String outcome = demo == Role.ADMIN ? "left unchanged, never promoted" : "left unchanged";
        return "account " + email + " already exists as " + article(existing) + " " + existing
                + ", not the demo's " + demo + ": " + outcome;
    }

    private static String article(Role role) {
        return role == Role.ADMIN ? "an" : "a";
    }

    // ---- Helpers ----

    /** The timestamp for new rows, from the application clock at PostgreSQL's precision, as JPA auditing does. */
    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
    }

    /** Fails fast when seeding is on but the demo password is missing or breaks the password rules. */
    private static String requireUsable(String password) {
        if (password == null || password.isBlank()) {
            throw new IllegalStateException("Demo seeding is enabled (app.demo.seed-enabled=true), but no demo password "
                    + "is set. Set STUDYROOM_DEMO_PASSWORD, in the environment or in .env (see README).");
        }
        PasswordPolicy.problemWith(password).ifPresent(problem -> {
            throw new IllegalStateException("The demo password (STUDYROOM_DEMO_PASSWORD) " + problem + ".");
        });
        return password;
    }
}
