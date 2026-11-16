import {
  keepPreviousData,
  useMutation,
  useQueries,
  useQuery,
  useQueryClient,
  type QueryClient,
} from '@tanstack/react-query';
import {
  addSeats,
  cancelReservationAsAdmin,
  changeRoomStatus,
  createRoom,
  getAdminRoom,
  searchAdminReservations,
  searchAdminRooms,
  updateRoom,
  updateSeat,
  type AdminReservation,
  type AdminReservationSearch,
  type AdminRoomDetails,
  type AdminRoomSearch,
  type AdminRoomSummary,
  type AdminSeat,
  type CreateRoomRequest,
  type NewSeat,
  type UpdateRoomRequest,
  type UpdateSeatRequest,
} from './admin';
import { isApiError, outcomeUnknown } from './ApiError';
import type { ReservationStatus } from './types';

/**
 * The administrators' server state. Every key starts with 'admin', so it's all dropped when the account
 * stops being an administrator (AuthProvider), and a change invalidates exactly the admin data it affects,
 * plus the student views of the same rooms and reservations.
 */
export const adminKeys = {
  all: ['admin'] as const,
  rooms: ['admin', 'rooms'] as const,
  roomList: (search: AdminRoomSearch) => ['admin', 'rooms', 'list', search] as const,
  roomCount: (active: boolean) => ['admin', 'rooms', 'count', active] as const,
  allRooms: ['admin', 'rooms', 'all'] as const,
  room: (id: number) => ['admin', 'rooms', 'detail', id] as const,
  reservations: ['admin', 'reservations'] as const,
  reservationList: (search: AdminReservationSearch) => ['admin', 'reservations', 'list', search] as const,
  reservationCount: (filter: ReservationCountFilter) => ['admin', 'reservations', 'count', filter] as const,
};

export function useAdminRoomsQuery(search: AdminRoomSearch) {
  return useQuery({
    queryKey: adminKeys.roomList(search),
    queryFn: ({ signal }) => searchAdminRooms(search, signal),
    placeholderData: keepPreviousData,
  });
}

/** One room with all its seats; nothing is asked while `id` is undefined. */
export function useAdminRoomQuery(id: number | undefined) {
  return useQuery({
    queryKey: adminKeys.room(id ?? 0),
    queryFn: ({ signal }) => getAdminRoom(id ?? 0, signal),
    enabled: id !== undefined,
  });
}

/** How many rooms are active (or inactive): one row's request, read for its total. */
export function useAdminRoomCountQuery(active: boolean) {
  return useQuery({
    queryKey: adminKeys.roomCount(active),
    queryFn: async ({ signal }) =>
      (await searchAdminRooms({ active, amenities: [], page: 0, size: 1, sort: 'code,asc' }, signal))
        .totalElements,
  });
}

export const ALL_ROOMS_PAGE_SIZE = 50;
/** At most this many pages are read for "every room": 1,000 rooms. */
export const ALL_ROOMS_MAX_PAGES = 20;

export interface AllRooms {
  readonly rooms: readonly AdminRoomSummary[];
  /** How many rooms the server has. */
  readonly total: number;
  /** False when there were more rooms than ALL_ROOMS_MAX_PAGES pages hold: totals over them would be wrong. */
  readonly complete: boolean;
}

/** Every room, page after page (50 each, the backend's maximum), up to ALL_ROOMS_MAX_PAGES pages. */
export async function fetchAllAdminRooms(signal?: AbortSignal): Promise<AllRooms> {
  const rooms: AdminRoomSummary[] = [];
  let total = 0;
  for (let page = 0; page < ALL_ROOMS_MAX_PAGES; page += 1) {
    const result = await searchAdminRooms(
      { amenities: [], page, size: ALL_ROOMS_PAGE_SIZE, sort: 'code,asc' },
      signal,
    );
    rooms.push(...result.content);
    total = result.totalElements;
    if (page + 1 >= result.totalPages) {
      return { rooms, total, complete: true };
    }
  }
  return { rooms, total, complete: rooms.length >= total };
}

export function useAllAdminRoomsQuery() {
  return useQuery({ queryKey: adminKeys.allRooms, queryFn: ({ signal }) => fetchAllAdminRooms(signal) });
}

export function useAdminReservationsQuery(search: AdminReservationSearch | null) {
  return useQuery({
    queryKey: adminKeys.reservationList(search ?? EMPTY_SEARCH),
    queryFn: ({ signal }) => {
      if (search === null) {
        throw new Error('No valid search');
      }
      return searchAdminReservations(search, signal);
    },
    enabled: search !== null,
    placeholderData: keepPreviousData,
  });
}

const EMPTY_SEARCH: AdminReservationSearch = { statuses: [], page: 0, size: 1, sort: 'startTime,desc' };

/** A count of reservations: statuses, and optionally the window they must overlap. */
export interface ReservationCountFilter {
  readonly statuses: readonly ReservationStatus[];
  readonly from?: string;
  readonly to?: string;
}

async function countReservations(filter: ReservationCountFilter, signal: AbortSignal): Promise<number> {
  const result = await searchAdminReservations(
    { statuses: filter.statuses, from: filter.from, to: filter.to, page: 0, size: 1, sort: 'startTime,desc' },
    signal,
  );
  return result.totalElements;
}

/** How many reservations match each filter: one row's request each, read for its total. */
export function useAdminReservationCountsQuery(filters: readonly ReservationCountFilter[]) {
  return useQueries({
    queries: filters.map((filter) => ({
      queryKey: adminKeys.reservationCount(filter),
      queryFn: ({ signal }: { signal: AbortSignal }) => countReservations(filter, signal),
    })),
  });
}

/**
 * After a room changed: its new copy (with its new version) in the cache, every other admin room query
 * fetched again, and the student views of rooms too.
 */
function roomChanged(queryClient: QueryClient, room: AdminRoomDetails): Promise<void> {
  queryClient.setQueryData(adminKeys.room(room.id), room);
  return Promise.all([
    queryClient.invalidateQueries({
      queryKey: adminKeys.rooms,
      predicate: (query) => !(query.queryKey[2] === 'detail' && query.queryKey[3] === room.id),
    }),
    queryClient.invalidateQueries({ queryKey: ['rooms'] }),
  ]).then(() => undefined);
}

/**
 * A stale version or a vanished room: the copy on screen is out of date, so it's read again. So is it when
 * the change may have been made although no answer said so (outcomeUnknown).
 */
function refreshAfterConflict(queryClient: QueryClient, error: unknown, roomId: number): void {
  if ((isApiError(error) && (error.status === 409 || error.status === 404)) || outcomeUnknown(error)) {
    void queryClient.invalidateQueries({ queryKey: adminKeys.room(roomId) });
    void queryClient.invalidateQueries({ queryKey: adminKeys.rooms });
  }
}

export function useCreateRoom() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (request: CreateRoomRequest) => createRoom(request),
    onSuccess: (room) => roomChanged(queryClient, room),
  });
}

export function useUpdateRoom(roomId: number) {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (request: UpdateRoomRequest) => updateRoom(roomId, request),
    onSuccess: (room) => roomChanged(queryClient, room),
    onError: (error) => {
      refreshAfterConflict(queryClient, error, roomId);
    },
  });
}

export function useChangeRoomStatus(roomId: number) {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({ active, version }: { active: boolean; version: number }) =>
      changeRoomStatus(roomId, active, version),
    onSuccess: (room) => roomChanged(queryClient, room),
    onError: (error) => {
      refreshAfterConflict(queryClient, error, roomId);
    },
  });
}

/** After seats were added or changed: the room, its counts and the lists, and the student views. */
function seatsChanged(queryClient: QueryClient): Promise<void> {
  return Promise.all([
    queryClient.invalidateQueries({ queryKey: adminKeys.rooms }),
    queryClient.invalidateQueries({ queryKey: ['rooms'] }),
  ]).then(() => undefined);
}

export function useAddSeats(roomId: number) {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (seats: readonly NewSeat[]) => addSeats(roomId, seats),
    onSuccess: () => seatsChanged(queryClient),
    onError: (error) => {
      refreshAfterConflict(queryClient, error, roomId);
    },
  });
}

export function useUpdateSeat(roomId: number) {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({ seatId, request }: { seatId: number; request: UpdateSeatRequest }) =>
      updateSeat(seatId, request),
    onSuccess: (seat: AdminSeat) => {
      // The seat's new version at once, so a second change right after isn't refused as stale.
      queryClient.setQueryData<AdminRoomDetails>(adminKeys.room(roomId), (room) => {
        if (room === undefined) {
          return room;
        }
        const seats = room.seats.map((item) => (item.id === seat.id ? seat : item));
        return { ...room, seats, activeSeats: seats.filter((item) => item.active).length };
      });
      return seatsChanged(queryClient);
    },
    onError: (error) => {
      refreshAfterConflict(queryClient, error, roomId);
    },
  });
}

export function useCancelReservationAsAdmin() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({ id, reason }: { id: number; reason?: string }) => cancelReservationAsAdmin(id, reason),
    onSuccess: (reservation: AdminReservation) =>
      Promise.all([
        queryClient.invalidateQueries({ queryKey: adminKeys.reservations }),
        queryClient.invalidateQueries({ queryKey: ['reservations'] }),
        queryClient.invalidateQueries({ queryKey: ['rooms', 'availability', reservation.room.id] }),
      ]).then(() => undefined),
    onError: (error) => {
      if ((isApiError(error) && (error.status === 409 || error.status === 404)) || outcomeUnknown(error)) {
        void queryClient.invalidateQueries({ queryKey: adminKeys.reservations });
      }
    },
  });
}
