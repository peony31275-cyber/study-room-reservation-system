package com.studyroom.room;

/** One amenity of one room: a row of the query that loads the amenities of a whole page of rooms. */
record RoomAmenity(long roomId, Amenity amenity) {
}
