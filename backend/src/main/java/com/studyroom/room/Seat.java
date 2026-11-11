package com.studyroom.room;

import com.studyroom.common.persistence.AuditableEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.util.Locale;
import java.util.Objects;

/**
 * A bookable seat, mapped to the {@code seat} table.
 *
 * <ul>
 *   <li>A seat belongs to exactly one room for its whole life. The association is set in the
 *       constructor, has no setter, and is never written by an update
 *       ({@code updatable = false}). The database also rejects any attempt to move a seat.</li>
 *   <li>Seats are retired by {@link #deactivate()}, never deleted, so reservation history stays
 *       intact.</li>
 *   <li>Every update increments {@link #getVersion() version}, so a stale copy can't overwrite newer
 *       data.</li>
 * </ul>
 */
@Entity
@Table(name = "seat")
public class Seat extends AuditableEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Loaded lazily: seat queries rarely need the room's details. */
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "room_id", nullable = false, updatable = false)
    private Room room;

    @Column(name = "label", nullable = false, length = 10)
    private String label;

    @Column(name = "has_power_outlet", nullable = false)
    private boolean hasPowerOutlet;

    @Column(name = "near_window", nullable = false)
    private boolean nearWindow;

    @Column(name = "active", nullable = false)
    private boolean active;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    /** For JPA only. */
    protected Seat() {
    }

    /**
     * Creates an active seat in {@code room}.
     *
     * @param label in any capitalization; stored normalized (see {@link #normalizeLabel})
     */
    public Seat(Room room, String label, boolean hasPowerOutlet, boolean nearWindow) {
        this.room = Objects.requireNonNull(room, "room must not be null");
        this.label = normalizeLabel(label);
        this.hasPowerOutlet = hasPowerOutlet;
        this.nearWindow = nearWindow;
        this.active = true;
    }

    /**
     * Returns the canonical stored form of a seat label: surrounding whitespace removed and
     * upper-cased. Repository lookups by label expect this form.
     */
    public static String normalizeLabel(String label) {
        if (label == null || label.isBlank()) {
            throw new IllegalArgumentException("label must not be blank");
        }
        return label.strip().toUpperCase(Locale.ROOT);
    }

    public Long getId() {
        return id;
    }

    /** The seat's room. A lazy reference: reading anything but its id needs an open session. */
    public Room getRoom() {
        return room;
    }

    /** The room's id, available without loading the room. */
    public Long getRoomId() {
        return room.getId();
    }

    public String getLabel() {
        return label;
    }

    public boolean hasPowerOutlet() {
        return hasPowerOutlet;
    }

    public boolean isNearWindow() {
        return nearWindow;
    }

    public boolean isActive() {
        return active;
    }

    public long getVersion() {
        return version;
    }

    public void relabel(String newLabel) {
        this.label = normalizeLabel(newLabel);
    }

    public void changeFeatures(boolean newHasPowerOutlet, boolean newNearWindow) {
        this.hasPowerOutlet = newHasPowerOutlet;
        this.nearWindow = newNearWindow;
    }

    public void activate() {
        this.active = true;
    }

    /** Retires the seat. It stays in the database, so its history remains intact. */
    public void deactivate() {
        this.active = false;
    }

    /** Refers to the room by id only, so it never initializes the lazy association. */
    @Override
    public String toString() {
        return "Seat[id=" + id + ", roomId=" + getRoomId() + ", label=" + label + ", active=" + active + "]";
    }
}
