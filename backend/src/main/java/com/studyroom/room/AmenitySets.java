package com.studyroom.room;

import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/** Unmodifiable amenity sets in declaration order, which is the order the API always lists them in. */
final class AmenitySets {

    private AmenitySets() {
    }

    /** The distinct amenities of {@code amenities}, without nulls; empty for {@code null}. */
    static Set<Amenity> copyOf(Collection<Amenity> amenities) {
        EnumSet<Amenity> copy = EnumSet.noneOf(Amenity.class);
        if (amenities != null) {
            for (Amenity amenity : amenities) {
                if (amenity != null) {
                    copy.add(amenity);
                }
            }
        }
        return Collections.unmodifiableSet(copy);
    }
}
