import { apiRequest } from './client';
import type { ReservationSort } from './reservations';
import type { RoomSort } from './rooms';
import type { Amenity, OpeningHours, Page, ReservationStatus, RoomType } from './types';

/*
 * The administrators' API (/api/v1/admin/**, ADMIN only), as its Java records define it (com.studyroom.room
 * and com.studyroom.reservation). Every request body is built field by field from the documented members,
 * never spread from a form's state, so nothing the backend doesn't know (and would refuse) is ever sent.
 */

/** GET /api/v1/admin/rooms (AdminRoomSummaryResponse): every room, inactive ones included. */
export interface AdminRoomSummary {
  readonly id: number;
  readonly code: string;
  readonly name: string;
  readonly floor: number;
  readonly roomType: RoomType;
  readonly openingHours: OpeningHours;
  readonly amenities: readonly Amenity[];
  /** Whether students can see the room. */
  readonly active: boolean;
  /** Every seat, retired ones included. */
  readonly totalSeats: number;
  /** The seats in service: the room's capacity. */
  readonly activeSeats: number;
  /** Optimistic-locking version: sent back with the next change. */
  readonly version: number;
  readonly updatedAt: string;
}

/** A seat as administrators see it (AdminSeatResponse), retired or not. */
export interface AdminSeat {
  readonly id: number;
  readonly roomId: number;
  readonly label: string;
  readonly hasPowerOutlet: boolean;
  readonly nearWindow: boolean;
  /** False for a retired seat. */
  readonly active: boolean;
  readonly version: number;
}

/** GET /api/v1/admin/rooms/{id} (AdminRoomDetailsResponse), and the answer to every change of a room. */
export interface AdminRoomDetails extends AdminRoomSummary {
  readonly description: string | null;
  /** Every seat, retired ones included, in natural label order (A2 before A10). */
  readonly seats: readonly AdminSeat[];
  readonly createdAt: string;
}

/** POST /api/v1/admin/rooms (CreateRoomRequest). The code is stored upper-case and must be unique. */
export interface CreateRoomRequest {
  readonly code: string;
  readonly name: string;
  readonly floor: number;
  readonly roomType: RoomType;
  readonly description?: string;
  readonly openingHours: OpeningHours;
  readonly amenities: readonly Amenity[];
  /** Whether students can see the room at once (the backend's default is true). */
  readonly active: boolean;
}

/**
 * PATCH /api/v1/admin/rooms/{id} (UpdateRoomRequest): a partial update. Members left out keep their
 * values; `amenities` replaces the whole set; an empty `description` removes it; `openingHours` needs both
 * times. The status has its own endpoint. `version` is the one the change is based on.
 */
export interface UpdateRoomRequest {
  readonly code?: string;
  readonly name?: string;
  readonly floor?: number;
  readonly roomType?: RoomType;
  readonly description?: string;
  readonly openingHours?: OpeningHours;
  readonly amenities?: readonly Amenity[];
  readonly version: number;
}

/** One seat of POST /api/v1/admin/rooms/{id}/seats (CreateSeatsRequest.NewSeat). */
export interface NewSeat {
  readonly label: string;
  readonly hasPowerOutlet: boolean;
  readonly nearWindow: boolean;
}

/** The most seats one request may create (RoomInputRules.MAX_NEW_SEATS). */
export const MAX_NEW_SEATS = 200;

/** PATCH /api/v1/admin/seats/{id} (UpdateSeatRequest): a partial update, like a room's. */
export interface UpdateSeatRequest {
  readonly label?: string;
  readonly hasPowerOutlet?: boolean;
  readonly nearWindow?: boolean;
  /** false retires the seat, true puts it back in service. */
  readonly active?: boolean;
  readonly version: number;
}

/** A reservation as administrators see it (AdminReservationResponse): with its owner, never more. */
export interface AdminReservation {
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
  /** Name and email are null only if the account is gone, which the database prevents. */
  readonly owner: { readonly id: number; readonly fullName: string | null; readonly email: string | null };
  readonly createdAt: string;
  readonly updatedAt: string;
  readonly checkedInAt: string | null;
  readonly cancelledAt: string | null;
  /** The account that cancelled it: its owner, or an administrator. */
  readonly cancelledByUserId: number | null;
  readonly cancellationReason: string | null;
  readonly version: number;
}

/** GET /api/v1/admin/rooms: the student search's filters, sorting and paging, plus the status. */
export interface AdminRoomSearch {
  /** true or false selects one status; undefined lists both. */
  readonly active?: boolean;
  readonly floor?: number;
  readonly type?: RoomType;
  readonly amenities: readonly Amenity[];
  readonly minSeats?: number;
  readonly page: number;
  readonly size: number;
  readonly sort: RoomSort;
}

/** GET /api/v1/admin/reservations: each filter given must hold; `from`/`to` keep those overlapping [from, to). */
export interface AdminReservationSearch {
  readonly userId?: number;
  readonly roomId?: number;
  readonly seatId?: number;
  readonly statuses: readonly ReservationStatus[];
  readonly from?: string;
  readonly to?: string;
  readonly page: number;
  readonly size: number;
  readonly sort: ReservationSort;
}

const ROOMS_PATH = '/admin/rooms';

function roomPath(id: number): string {
  return `${ROOMS_PATH}/${encodeURIComponent(String(id))}`;
}

export function searchAdminRooms(
  search: AdminRoomSearch,
  signal?: AbortSignal,
): Promise<Page<AdminRoomSummary>> {
  return apiRequest<Page<AdminRoomSummary>>(ROOMS_PATH, {
    query: {
      active: search.active,
      floor: search.floor,
      type: search.type,
      amenity: search.amenities,
      minSeats: search.minSeats,
      page: search.page,
      size: search.size,
      sort: search.sort,
    },
    signal,
  });
}

export function getAdminRoom(id: number, signal?: AbortSignal): Promise<AdminRoomDetails> {
  return apiRequest<AdminRoomDetails>(roomPath(id), { signal });
}

export function createRoom(request: CreateRoomRequest): Promise<AdminRoomDetails> {
  return apiRequest<AdminRoomDetails>(ROOMS_PATH, {
    method: 'POST',
    body: {
      code: request.code,
      name: request.name,
      floor: request.floor,
      roomType: request.roomType,
      ...(request.description === undefined ? {} : { description: request.description }),
      openingHours: { opensAt: request.openingHours.opensAt, closesAt: request.openingHours.closesAt },
      amenities: [...request.amenities],
      active: request.active,
    },
  });
}

export function updateRoom(id: number, request: UpdateRoomRequest): Promise<AdminRoomDetails> {
  const body: Record<string, unknown> = {};
  if (request.code !== undefined) {
    body.code = request.code;
  }
  if (request.name !== undefined) {
    body.name = request.name;
  }
  if (request.floor !== undefined) {
    body.floor = request.floor;
  }
  if (request.roomType !== undefined) {
    body.roomType = request.roomType;
  }
  if (request.description !== undefined) {
    body.description = request.description;
  }
  if (request.openingHours !== undefined) {
    body.openingHours = { opensAt: request.openingHours.opensAt, closesAt: request.openingHours.closesAt };
  }
  if (request.amenities !== undefined) {
    body.amenities = [...request.amenities];
  }
  body.version = request.version;
  return apiRequest<AdminRoomDetails>(roomPath(id), { method: 'PATCH', body });
}

/** PATCH /api/v1/admin/rooms/{id}/status. Deactivating is refused while reservations that haven't ended remain. */
export function changeRoomStatus(id: number, active: boolean, version: number): Promise<AdminRoomDetails> {
  return apiRequest<AdminRoomDetails>(`${roomPath(id)}/status`, {
    method: 'PATCH',
    body: { active, version },
  });
}

/** POST /api/v1/admin/rooms/{id}/seats: all of them or none, in one transaction. */
export function addSeats(roomId: number, seats: readonly NewSeat[]): Promise<AdminSeat[]> {
  return apiRequest<AdminSeat[]>(`${roomPath(roomId)}/seats`, {
    method: 'POST',
    body: {
      seats: seats.map((seat) => ({
        label: seat.label,
        hasPowerOutlet: seat.hasPowerOutlet,
        nearWindow: seat.nearWindow,
      })),
    },
  });
}

export function updateSeat(id: number, request: UpdateSeatRequest): Promise<AdminSeat> {
  const body: Record<string, unknown> = {};
  if (request.label !== undefined) {
    body.label = request.label;
  }
  if (request.hasPowerOutlet !== undefined) {
    body.hasPowerOutlet = request.hasPowerOutlet;
  }
  if (request.nearWindow !== undefined) {
    body.nearWindow = request.nearWindow;
  }
  if (request.active !== undefined) {
    body.active = request.active;
  }
  body.version = request.version;
  return apiRequest<AdminSeat>(`/admin/seats/${encodeURIComponent(String(id))}`, { method: 'PATCH', body });
}

export function searchAdminReservations(
  search: AdminReservationSearch,
  signal?: AbortSignal,
): Promise<Page<AdminReservation>> {
  return apiRequest<Page<AdminReservation>>('/admin/reservations', {
    query: {
      userId: search.userId,
      roomId: search.roomId,
      seatId: search.seatId,
      status: search.statuses,
      from: search.from,
      to: search.to,
      page: search.page,
      size: search.size,
      sort: search.sort,
    },
    signal,
  });
}

/**
 * DELETE /api/v1/admin/reservations/{id}: cancels a CONFIRMED reservation that hasn't ended, even after its
 * owner's cutoff. The optional reason (one line, at most 255 characters) is shown to the owner.
 */
export function cancelReservationAsAdmin(id: number, reason?: string): Promise<AdminReservation> {
  return apiRequest<AdminReservation>(`/admin/reservations/${encodeURIComponent(String(id))}`, {
    method: 'DELETE',
    query: { reason },
  });
}
