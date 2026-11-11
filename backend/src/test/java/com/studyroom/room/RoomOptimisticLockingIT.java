package com.studyroom.room;

import static com.studyroom.support.TestClockConfiguration.START;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.studyroom.support.MutableClock;
import com.studyroom.support.PostgresJpaTest;
import java.time.LocalTime;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Optimistic locking of {@link Room} and {@link Seat} across real, committed PostgreSQL
 * transactions.
 *
 * <p>The test-managed transaction is switched off, so every transaction boundary here is explicit.
 * A typical test interleaves two transactions: A reads a row, a concurrent transaction B updates
 * and commits it, then A writes its now-stale copy. These tests commit, so they only create rooms
 * whose codes start with {@code LOCK-} and delete them after each test.
 */
@PostgresJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class RoomOptimisticLockingIT {

    @Autowired
    private RoomRepository rooms;

    @Autowired
    private SeatRepository seats;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private MutableClock clock;

    @Autowired
    private DataSource dataSource;

    private TransactionTemplate transaction;
    private TransactionTemplate concurrentTransaction;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        clock.setInstant(START);
        transaction = new TransactionTemplate(transactionManager);
        concurrentTransaction = new TransactionTemplate(transactionManager);
        concurrentTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        jdbc = new JdbcTemplate(dataSource);
    }

    @AfterEach
    void deleteCommittedRows() {
        jdbc.update("DELETE FROM seat WHERE room_id IN (SELECT id FROM room WHERE code LIKE 'LOCK-%')");
        jdbc.update("DELETE FROM room_amenity WHERE room_id IN (SELECT id FROM room WHERE code LIKE 'LOCK-%')");
        jdbc.update("DELETE FROM room WHERE code LIKE 'LOCK-%'");
    }

    @Test
    void eachCommittedUpdateIncrementsTheStoredVersion() {
        Long id = transaction.execute(status -> rooms.save(newRoom("LOCK-1")).getId());

        transaction.executeWithoutResult(status -> rooms.findById(id).orElseThrow().rename("Renamed Once"));
        transaction.executeWithoutResult(status -> rooms.findById(id).orElseThrow().rename("Renamed Twice"));

        assertThat(roomVersion(id)).isEqualTo(2);
    }

    @Test
    void aConcurrentStaleRoomUpdateIsRejected() {
        Long id = transaction.execute(status -> rooms.save(newRoom("LOCK-2")).getId());

        Throwable thrown = catchThrowable(() -> transaction.executeWithoutResult(status -> {
            Room roomReadByA = rooms.findById(id).orElseThrow();                       // A reads version 0

            concurrentTransaction.executeWithoutResult(inner ->                         // B commits version 1
                    rooms.findById(id).orElseThrow().rename("Renamed by B"));

            roomReadByA.rename("Renamed by A");                                         // A's change is based on version 0
            rooms.flush();                                                              // UPDATE ... WHERE version = 0 matches no row
        }));

        assertThat(thrown).isInstanceOf(ObjectOptimisticLockingFailureException.class);
        assertThat(roomName(id)).as("B's committed change survived").isEqualTo("Renamed by B");
        assertThat(roomVersion(id)).isEqualTo(1);
    }

    @Test
    void aStaleDetachedRoomCannotOverwriteNewerData() {
        // A client read the room (version 0), someone else updated it, then the client sends its copy back.
        Long id = transaction.execute(status -> rooms.save(newRoom("LOCK-3")).getId());
        Room clientCopy = transaction.execute(status -> rooms.findById(id).orElseThrow());
        transaction.executeWithoutResult(status -> rooms.findById(id).orElseThrow().rename("Newer Name"));

        clientCopy.rename("Stale Name");
        Throwable thrown = catchThrowable(() -> transaction.executeWithoutResult(status -> rooms.save(clientCopy)));

        assertThat(thrown).isInstanceOf(ObjectOptimisticLockingFailureException.class);
        assertThat(roomName(id)).isEqualTo("Newer Name");
    }

    @Test
    void aConcurrentStaleAmenityChangeIsRejected() {
        Long id = transaction.execute(status -> rooms.save(newRoom("LOCK-4")).getId());

        Throwable thrown = catchThrowable(() -> transaction.executeWithoutResult(status -> {
            Room roomReadByA = rooms.findById(id).orElseThrow();

            concurrentTransaction.executeWithoutResult(inner ->
                    rooms.findById(id).orElseThrow().changeOpeningHours(LocalTime.of(9, 0), LocalTime.of(17, 0)));

            roomReadByA.addAmenity(Amenity.PROJECTOR);
            rooms.flush();
        }));

        assertThat(thrown).isInstanceOf(ObjectOptimisticLockingFailureException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_amenity WHERE room_id = ?", Integer.class, id))
                .as("the stale amenity change was rolled back")
                .isZero();
    }

    @Test
    void aConcurrentStaleSeatUpdateIsRejected() {
        Long seatId = transaction.execute(status -> {
            Room room = rooms.save(newRoom("LOCK-5"));
            return seats.save(new Seat(room, "A1", false, false)).getId();
        });

        Throwable thrown = catchThrowable(() -> transaction.executeWithoutResult(status -> {
            Seat seatReadByA = seats.findById(seatId).orElseThrow();

            concurrentTransaction.executeWithoutResult(inner -> seats.findById(seatId).orElseThrow().deactivate());

            seatReadByA.relabel("A2");
            seats.flush();
        }));

        assertThat(thrown).isInstanceOf(ObjectOptimisticLockingFailureException.class);
        assertThat(jdbc.queryForMap("SELECT label, active, version FROM seat WHERE id = ?", seatId))
                .as("B's committed change survived; A's stale change didn't")
                .containsEntry("label", "A1")
                .containsEntry("active", false)
                .containsEntry("version", 1L);
    }

    private static Room newRoom(String code) {
        return new Room(code, "Locking Room", 1, RoomType.GROUP, LocalTime.of(8, 0), LocalTime.of(22, 0));
    }

    private long roomVersion(Long id) {
        return jdbc.queryForObject("SELECT version FROM room WHERE id = ?", Long.class, id);
    }

    private String roomName(Long id) {
        return jdbc.queryForObject("SELECT name FROM room WHERE id = ?", String.class, id);
    }
}
