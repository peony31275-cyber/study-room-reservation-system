/**
 * The backend's request and response bodies, as its Java records define them (com.studyroom.*). Instants
 * are ISO-8601 strings in UTC ("2026-11-20T18:00:00Z"); local times are "HH:mm:ss".
 */

export type Role = 'STUDENT' | 'ADMIN';

/** GET /api/v1/users/me (UserResponse); POST /api/v1/auth/register answers the same shape. */
export interface UserAccount {
  readonly id: number;
  readonly email: string;
  readonly fullName: string;
  readonly role: Role;
}

/** POST /api/v1/auth/login (AccessTokenResponse). */
export interface AccessToken {
  readonly accessToken: string;
  readonly tokenType: 'Bearer';
  /** Seconds until the token expires. */
  readonly expiresIn: number;
}

/** POST /api/v1/auth/register: exactly these members; any other is refused (400). */
export interface RegistrationRequest {
  readonly email: string;
  readonly password: string;
  readonly fullName: string;
}

export const ROOM_TYPES = ['QUIET', 'GROUP', 'COMPUTER'] as const;
export type RoomType = (typeof ROOM_TYPES)[number];

export const AMENITIES = ['WHITEBOARD', 'PROJECTOR', 'DISPLAY_SCREEN', 'MONITOR'] as const;
export type Amenity = (typeof AMENITIES)[number];

export interface OpeningHours {
  /** Local time in the library's time zone, "HH:mm:ss". */
  readonly opensAt: string;
  readonly closesAt: string;
}

/** One page of a paged list (PageResponse). */
export interface Page<T> {
  readonly content: readonly T[];
  /** The page number, from 0. */
  readonly page: number;
  readonly size: number;
  readonly totalElements: number;
  readonly totalPages: number;
}

/** GET /api/v1/rooms (RoomSummaryResponse). */
export interface RoomSummary {
  readonly id: number;
  readonly code: string;
  readonly name: string;
  readonly floor: number;
  readonly roomType: RoomType;
  readonly openingHours: OpeningHours;
  readonly amenities: readonly Amenity[];
  /** The room's capacity: its seats in service. Not the seats free at a particular time. */
  readonly activeSeats: number;
}

/** GET /api/v1/rooms/{id} (RoomDetailsResponse). */
export interface RoomDetails {
  readonly id: number;
  readonly code: string;
  readonly name: string;
  readonly floor: number;
  readonly roomType: RoomType;
  readonly description: string | null;
  readonly openingHours: OpeningHours;
  readonly amenities: readonly Amenity[];
  readonly totalSeats: number;
  readonly activeSeats: number;
}

/** GET /api/v1/rooms/{id}/seats (SeatResponse): the room's active seats, in natural label order. */
export interface Seat {
  readonly id: number;
  readonly label: string;
  readonly hasPowerOutlet: boolean;
  readonly nearWindow: boolean;
  readonly active: boolean;
}

/** One free seat of an availability answer (AvailableSeatResponse). */
export interface AvailableSeat {
  readonly id: number;
  readonly label: string;
  readonly hasPowerOutlet: boolean;
  readonly nearWindow: boolean;
}

/** GET /api/v1/rooms/{id}/availability (RoomAvailabilityResponse). Informational: only a booking decides. */
export interface RoomAvailability {
  readonly roomId: number;
  readonly roomCode: string;
  readonly roomName: string;
  readonly startTime: string;
  readonly endTime: string;
  readonly activeSeats: number;
  readonly availableSeats: readonly AvailableSeat[];
}

export const RESERVATION_STATUSES = ['CONFIRMED', 'CHECKED_IN', 'COMPLETED', 'CANCELLED', 'NO_SHOW'] as const;
export type ReservationStatus = (typeof RESERVATION_STATUSES)[number];

/** A reservation (ReservationResponse). */
export interface Reservation {
  readonly id: number;
  readonly status: ReservationStatus;
  readonly startTime: string;
  readonly endTime: string;
  readonly room: {
    readonly id: number;
    readonly code: string;
    readonly name: string;
    readonly floor: number;
  };
  readonly seat: { readonly id: number; readonly label: string };
  readonly createdAt: string;
  readonly checkedInAt: string | null;
  readonly cancelledAt: string | null;
  readonly cancelledBy: 'OWNER' | 'ADMINISTRATOR' | null;
  readonly cancellationReason: string | null;
  /** 0 when booked, one more with every change: of two copies, the higher version is newer. */
  readonly version: number;
}

/** POST /api/v1/reservations: timestamps with an explicit offset; any other member is refused (400). */
export interface CreateReservationRequest {
  readonly seatId: number;
  readonly startTime: string;
  readonly endTime: string;
}

export interface FieldError {
  readonly field: string;
  readonly message: string;
}
