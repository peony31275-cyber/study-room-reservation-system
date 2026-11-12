package com.studyroom.room;

import com.studyroom.common.persistence.AuditableEntity;
import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.LocalTime;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * A bookable study room, mapped to the {@code room} table, with its amenities in
 * {@code room_amenity}.
 *
 * <ul>
 *   <li>Capacity isn't a field: it's the number of active seats, counted from the {@code seat} table.</li>
 *   <li>Seats refer to their room, but the room doesn't hold a seat collection. Seats are loaded
 *       through the seat repository, which keeps this entity small and avoids a bidirectional
 *       association.</li>
 *   <li>Rooms are deactivated, never deleted.</li>
 *   <li>Every update increments {@link #getVersion() version}, so a stale copy can't overwrite newer
 *       data. Amenity changes count as updates.</li>
 * </ul>
 */
@Entity
@Table(name = "room")
public class Room extends AuditableEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "code", nullable = false, length = 20)
    private String code;

    @Column(name = "name", nullable = false, length = 100)
    private String name;

    @Column(name = "floor", nullable = false)
    private short floor;

    @Enumerated(EnumType.STRING)
    @Column(name = "room_type", nullable = false, length = 16)
    private RoomType type;

    @Column(name = "description", length = 500)
    private String description;

    @Column(name = "opens_at", nullable = false)
    private LocalTime opensAt;

    @Column(name = "closes_at", nullable = false)
    private LocalTime closesAt;

    @Column(name = "active", nullable = false)
    private boolean active;

    /** Value objects without identity of their own, so an element collection (loaded lazily). */
    @ElementCollection
    @CollectionTable(name = "room_amenity", joinColumns = @JoinColumn(name = "room_id"))
    @Enumerated(EnumType.STRING)
    @Column(name = "amenity", nullable = false, length = 32)
    private Set<Amenity> amenities = new HashSet<>();

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    /** For JPA only. */
    protected Room() {
    }

    /**
     * Creates an active room without amenities.
     *
     * @param code     in any capitalization; stored normalized (see {@link #normalizeCode})
     * @param closesAt must be after {@code opensAt}; opening hours never cross midnight
     */
    public Room(String code, String name, int floor, RoomType type, LocalTime opensAt, LocalTime closesAt) {
        this.code = normalizeCode(code);
        this.name = requireText(name, "name").strip();
        this.floor = toFloor(floor);
        this.type = Objects.requireNonNull(type, "type must not be null");
        setOpeningHours(opensAt, closesAt);
        this.active = true;
    }

    /**
     * Returns the canonical stored form of a room code: surrounding whitespace removed and
     * upper-cased. Repository lookups by code expect this form.
     */
    public static String normalizeCode(String code) {
        return requireText(code, "code").strip().toUpperCase(Locale.ROOT);
    }

    public Long getId() {
        return id;
    }

    public String getCode() {
        return code;
    }

    public String getName() {
        return name;
    }

    public int getFloor() {
        return floor;
    }

    public RoomType getType() {
        return type;
    }

    /** Optional free text; {@code null} when the room has no description. */
    public String getDescription() {
        return description;
    }

    public LocalTime getOpensAt() {
        return opensAt;
    }

    public LocalTime getClosesAt() {
        return closesAt;
    }

    public boolean isActive() {
        return active;
    }

    /** The room's amenities in declaration order, as an unmodifiable snapshot. */
    public Set<Amenity> getAmenities() {
        EnumSet<Amenity> snapshot = EnumSet.noneOf(Amenity.class);
        snapshot.addAll(amenities);
        return Collections.unmodifiableSet(snapshot);
    }

    public boolean hasAmenity(Amenity amenity) {
        return amenities.contains(amenity);
    }

    public long getVersion() {
        return version;
    }

    /**
     * Gives the room a new code. Its id stays the same, so its seats, and later its reservations,
     * stay attached.
     *
     * @param newCode in any capitalization; stored normalized (see {@link #normalizeCode})
     */
    public void changeCode(String newCode) {
        this.code = normalizeCode(newCode);
    }

    public void rename(String newName) {
        this.name = requireText(newName, "name").strip();
    }

    public void moveToFloor(int newFloor) {
        this.floor = toFloor(newFloor);
    }

    public void changeType(RoomType newType) {
        this.type = Objects.requireNonNull(newType, "type must not be null");
    }

    /** Sets or clears the description; blank text clears it. */
    public void changeDescription(String newDescription) {
        this.description = newDescription == null || newDescription.isBlank() ? null : newDescription.strip();
    }

    public void changeOpeningHours(LocalTime newOpensAt, LocalTime newClosesAt) {
        setOpeningHours(newOpensAt, newClosesAt);
    }

    /** Adds the amenity; returns {@code false} if the room already had it. */
    public boolean addAmenity(Amenity amenity) {
        return amenities.add(Objects.requireNonNull(amenity, "amenity must not be null"));
    }

    /** Removes the amenity; returns {@code false} if the room didn't have it. */
    public boolean removeAmenity(Amenity amenity) {
        return amenities.remove(amenity);
    }

    /**
     * Makes the room's amenities exactly {@code newAmenities}. Only the differences are applied, so
     * setting the amenities the room already has changes nothing and doesn't count as an update.
     *
     * @return whether the amenities changed
     */
    public boolean replaceAmenities(Collection<Amenity> newAmenities) {
        Objects.requireNonNull(newAmenities, "newAmenities must not be null");
        EnumSet<Amenity> wanted = EnumSet.noneOf(Amenity.class);
        for (Amenity amenity : newAmenities) {
            wanted.add(Objects.requireNonNull(amenity, "amenity must not be null"));
        }
        boolean removed = amenities.retainAll(wanted);
        boolean added = amenities.addAll(wanted);
        return removed || added;
    }

    public void activate() {
        this.active = true;
    }

    public void deactivate() {
        this.active = false;
    }

    /** Lists only simple columns, so it never triggers lazy loading of amenities. */
    @Override
    public String toString() {
        return "Room[id=" + id + ", code=" + code + ", type=" + type + ", active=" + active + "]";
    }

    private void setOpeningHours(LocalTime newOpensAt, LocalTime newClosesAt) {
        Objects.requireNonNull(newOpensAt, "opensAt must not be null");
        Objects.requireNonNull(newClosesAt, "closesAt must not be null");
        if (!newClosesAt.isAfter(newOpensAt)) {
            throw new IllegalArgumentException("closesAt must be after opensAt (opening hours can't cross midnight)");
        }
        this.opensAt = newOpensAt;
        this.closesAt = newClosesAt;
    }

    private static short toFloor(int floor) {
        if (floor < Short.MIN_VALUE || floor > Short.MAX_VALUE) {
            throw new IllegalArgumentException("floor out of range: " + floor);
        }
        return (short) floor;
    }

    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }
}
