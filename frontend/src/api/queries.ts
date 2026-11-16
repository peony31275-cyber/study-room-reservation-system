import {
  keepPreviousData,
  useMutation,
  useQuery,
  useQueryClient,
  type QueryClient,
} from '@tanstack/react-query';
import { isApiError, outcomeUnknown } from './ApiError';
import {
  cancelReservation,
  checkInReservation,
  createReservation,
  getReservation,
  listMyReservations,
  type ReservationSearch,
} from './reservations';
import { getAvailability, getRoom, getRoomSeats, searchRooms, type RoomSearch } from './rooms';
import type { CreateReservationRequest, Reservation } from './types';

/** Server state, by TanStack Query. Keys are hierarchical, so a change invalidates exactly what it affects. */
export const queryKeys = {
  rooms: {
    all: ['rooms'] as const,
    list: (search: RoomSearch) => ['rooms', 'list', search] as const,
    detail: (id: number) => ['rooms', 'detail', id] as const,
    seats: (id: number) => ['rooms', 'seats', id] as const,
    allAvailability: ['rooms', 'availability'] as const,
    availabilityOf: (id: number) => ['rooms', 'availability', id] as const,
    availability: (id: number, start: string, end: string) =>
      ['rooms', 'availability', id, start, end] as const,
  },
  reservations: {
    all: ['reservations'] as const,
    lists: ['reservations', 'list'] as const,
    list: (search: ReservationSearch) => ['reservations', 'list', search] as const,
    detail: (id: number) => ['reservations', 'detail', id] as const,
  },
};

export function useRoomsQuery(search: RoomSearch) {
  return useQuery({
    queryKey: queryKeys.rooms.list(search),
    queryFn: ({ signal }) => searchRooms(search, signal),
    // The previous page stays on screen while the next one loads.
    placeholderData: keepPreviousData,
  });
}

export function useRoomQuery(id: number) {
  return useQuery({ queryKey: queryKeys.rooms.detail(id), queryFn: ({ signal }) => getRoom(id, signal) });
}

export function useRoomSeatsQuery(id: number) {
  return useQuery({ queryKey: queryKeys.rooms.seats(id), queryFn: ({ signal }) => getRoomSeats(id, signal) });
}

/** The seats free for an interval, once one is chosen. A short staleness: seats are taken all the time. */
export function useAvailabilityQuery(roomId: number, interval: { start: string; end: string } | null) {
  return useQuery({
    queryKey: queryKeys.rooms.availability(roomId, interval?.start ?? '', interval?.end ?? ''),
    queryFn: ({ signal }) => {
      if (interval === null) {
        throw new Error('No interval chosen');
      }
      return getAvailability(roomId, interval.start, interval.end, signal);
    },
    enabled: interval !== null,
    staleTime: 10_000,
  });
}

export function useMyReservationsQuery(search: ReservationSearch) {
  return useQuery({
    queryKey: queryKeys.reservations.list(search),
    queryFn: ({ signal }) => listMyReservations(search, signal),
    placeholderData: keepPreviousData,
  });
}

export function useReservationQuery(id: number) {
  return useQuery({
    queryKey: queryKeys.reservations.detail(id),
    queryFn: ({ signal }) => getReservation(id, signal),
  });
}

/** After a reservation changed: its new copy (with its new version) in the cache, and every list redone. */
function reservationChanged(queryClient: QueryClient, reservation: Reservation): Promise<void> {
  queryClient.setQueryData(queryKeys.reservations.detail(reservation.id), reservation);
  return Promise.all([
    queryClient.invalidateQueries({ queryKey: queryKeys.reservations.lists }),
    queryClient.invalidateQueries({ queryKey: queryKeys.rooms.availabilityOf(reservation.room.id) }),
  ]).then(() => undefined);
}

/**
 * A refused change (409) means the copy shown is out of date: fetch the current one. So does a change that may
 * have been made although no answer said so (outcomeUnknown).
 */
function refreshAfterConflict(queryClient: QueryClient, error: unknown, reservationId: number): void {
  if ((isApiError(error) && (error.status === 409 || error.status === 404)) || outcomeUnknown(error)) {
    void queryClient.invalidateQueries({ queryKey: queryKeys.reservations.detail(reservationId) });
    void queryClient.invalidateQueries({ queryKey: queryKeys.reservations.lists });
  }
}

export function useCreateReservation() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (request: CreateReservationRequest) => createReservation(request),
    onSuccess: (reservation) => reservationChanged(queryClient, reservation),
    onError: (error) => {
      // The booking may have been made: the student's lists and every seat map are read again.
      if (outcomeUnknown(error)) {
        void queryClient.invalidateQueries({ queryKey: queryKeys.reservations.lists });
        void queryClient.invalidateQueries({ queryKey: queryKeys.rooms.allAvailability });
      }
    },
  });
}

export function useCancelReservation() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (id: number) => cancelReservation(id),
    onSuccess: (reservation) => reservationChanged(queryClient, reservation),
    onError: (error, id) => {
      refreshAfterConflict(queryClient, error, id);
    },
  });
}

export function useCheckIn() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (id: number) => checkInReservation(id),
    onSuccess: (reservation) => reservationChanged(queryClient, reservation),
    onError: (error, id) => {
      refreshAfterConflict(queryClient, error, id);
    },
  });
}
