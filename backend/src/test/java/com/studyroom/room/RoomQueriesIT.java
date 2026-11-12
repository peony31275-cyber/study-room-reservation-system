package com.studyroom.room;

import static com.studyroom.room.Amenity.WHITEBOARD;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.studyroom.support.SqlStatementRecorder;
import com.studyroom.support.TestcontainersConfiguration;
import com.studyroom.user.TestUsers;
import jakarta.persistence.EntityManager;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/**
 * The SQL behind room browsing, as Hibernate sends it ({@link SqlStatementRecorder}): PostgreSQL
 * filters, sorts, counts and pages, and every call runs a fixed number of statements, however many
 * rooms or seats it returns. Nothing is loaded once per room (no N+1), and Hibernate may never page
 * in memory.
 *
 * <p>The service is called directly on the test thread, so a recording holds exactly its statements,
 * without the per-request account lookup. Same context and fixture ({@link TestRooms}) as
 * {@link RoomBrowsingIT}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, TestUsers.class, TestRooms.class, SqlStatementRecorder.Registration.class})
class RoomQueriesIT {

    private static final RoomSort BY_CODE = RoomSort.parse("code");

    @Autowired
    private RoomBrowsingService service;

    @Autowired
    private TestRooms testRooms;

    @Autowired
    private EntityManager entityManager;

    private Map<String, Long> ids;

    @BeforeEach
    void startFromTheFixture() {
        ids = testRooms.reset();
    }

    // ---- Searching ----

    @Test
    void aFullPageIsOneQueryForTheRoomsOneForTheTotalAndOneEachForAmenitiesAndSeatCounts() {
        List<String> statements = SqlStatementRecorder.record(() -> service.search(RoomSearchCriteria.ANY, 0, 3, BY_CODE));

        assertThat(statements).hasSize(4);
        assertThat(statements.get(0)).as("the page of rooms")
                .startsWith("select").contains("from room ", "order by ", "offset ? rows fetch first ? rows only");
        assertThat(statements.get(1)).as("the total")
                .startsWith("select count(").contains("from room ").doesNotContain("order by", "fetch first");
        assertThat(statements.get(2)).as("the page's amenities, in one query")
                .contains("room_amenity", " in (?,?,?)");
        assertThat(statements.get(3)).as("the page's active-seat counts, in one query")
                .contains("from seat ", "count(", " in (?,?,?)", "group by");
    }

    @ParameterizedTest(name = "{0} rooms per page")
    @ValueSource(ints = {1, 2, 5, 7})
    void theNumberOfQueriesDoesNotGrowWithTheNumberOfRooms(int size) {
        List<String> onePerPage = SqlStatementRecorder.record(() -> service.search(RoomSearchCriteria.ANY, 0, 1, BY_CODE));
        List<String> statements = SqlStatementRecorder.record(() -> service.search(RoomSearchCriteria.ANY, 0, size, BY_CODE));

        assertThat(statements).hasSize(4);
        assertThat(statements).filteredOn(sql -> sql.contains("room_amenity")).hasSize(1);
        assertThat(statements).filteredOn(sql -> sql.contains("from seat ")).hasSize(1);
        // The same statements for one room as for seven, apart from the length of the id lists.
        assertThat(withoutIdLists(statements)).isEqualTo(withoutIdLists(onePerPage));
    }

    @Test
    void aFirstPageThatHoldsEveryRoomNeedsNoCountQuery() {
        // Seven rooms on a page of fifty: the page itself shows the total.
        List<String> statements = SqlStatementRecorder.record(() -> service.search(RoomSearchCriteria.ANY, 0, 50, BY_CODE));

        assertThat(statements).hasSize(3).noneMatch(sql -> sql.startsWith("select count("));
    }

    @Test
    void anEmptyFirstPageIsASingleQuery() {
        RoomSearchCriteria nowhere = new RoomSearchCriteria(9, null, Set.of(), null);

        assertThat(SqlStatementRecorder.record(() -> service.search(nowhere, 0, 10, BY_CODE))).hasSize(1);
    }

    @Test
    void everyFilterAndTheSortArePartOfTheRoomQuery() {
        RoomSearchCriteria criteria = new RoomSearchCriteria(2, RoomType.GROUP, Set.of(WHITEBOARD), 5);

        List<String> statements = SqlStatementRecorder.record(() -> service.search(criteria, 0, 10, RoomSort.parse("name,desc")));

        assertThat(statements.getFirst()).contains(
                ".active", ".floor=?", ".room_type=?",
                "exists(", "from room_amenity ", ".amenity=?",
                "(select count(", "from seat ", ")>=?",
                "order by ", ".name desc,", ".id",
                "offset ? rows fetch first ? rows only");
        // Amenities and seats are checked in subqueries, never joined: one row per room.
        assertThat(statements.getFirst()).doesNotContain(" join ");
    }

    @Test
    void theTotalIsCountedByTheDatabaseWithTheSameFilters() {
        // Three rooms have a whiteboard and at least one active seat; a page of one can't show the total.
        RoomSearchCriteria criteria = new RoomSearchCriteria(null, null, Set.of(WHITEBOARD), 1);

        List<String> statements = SqlStatementRecorder.record(() -> service.search(criteria, 0, 1, BY_CODE));

        assertThat(statements).hasSize(4);
        assertThat(statements.get(1)).startsWith("select count(")
                .contains("exists(", "from room_amenity ", "(select count(", "from seat ", ")>=?")
                .doesNotContain(" join ", "order by", "fetch first");
        assertThat(service.search(criteria, 0, 1, BY_CODE).getTotalElements()).isEqualTo(3);
    }

    // ---- Details and seats ----

    @Test
    void aRoomsDetailsAreTwoQueries() {
        List<String> statements = SqlStatementRecorder.record(() -> service.getRoom(ids.get("G-101")));

        assertThat(statements).hasSize(2);
        assertThat(statements.get(0)).as("the room with its amenities").contains("from room ", "left join room_amenity ");
        assertThat(statements.get(1)).as("both seat counts").contains("from seat ", "count(*)", "count(case when");
    }

    @Test
    void aRoomsSeatsAreOneQuery() {
        List<String> statements = SqlStatementRecorder.record(() -> service.getActiveSeats(ids.get("Q-101")));

        assertThat(statements).hasSize(1);
        assertThat(statements.getFirst()).contains("from seat ", "join room ", ".active");
    }

    @Test
    void onlyAnEmptySeatListAsksWhetherTheRoomExists() {
        // G-202 is active but has no active seats: an empty list, not a 404, so the room is checked too.
        assertThat(SqlStatementRecorder.record(() -> service.getActiveSeats(ids.get("G-202")))).hasSize(2);
    }

    // ---- In-memory pagination ----

    @Test
    void aCollectionFetchThatCanOnlyBePagedInMemoryFailsInstead() {
        // Hibernate 7 pages most collection fetches in SQL (the rooms in a derived table, then the
        // join), but not when the order uses the fetched collection. By default it would then load
        // every room and page in memory, with only a warning (HHH90003004).
        assertThatThrownBy(() -> entityManager
                        .createQuery("select r from Room r left join fetch r.amenities a order by r.name, a", Room.class)
                        .setMaxResults(2)
                        .getResultList())
                .hasMessageContaining("in-memory pagination was about to be applied")
                .hasMessageContaining("fail_on_pagination_over_collection_fetch");
    }

    /** The statements with every {@code in (?,?,...)} list shortened to one placeholder. */
    private static List<String> withoutIdLists(List<String> statements) {
        return statements.stream().map(sql -> sql.replaceAll(" in \\(\\?(,\\?)*\\)", " in (?)")).toList();
    }
}
