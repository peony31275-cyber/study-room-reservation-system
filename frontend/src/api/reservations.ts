import { apiRequest } from './client';
import type { CreateReservationRequest, Page, Reservation, ReservationStatus } from './types';

export type ReservationSort = 'startTime,asc' | 'startTime,desc' | 'createdAt,asc' | 'createdAt,desc';

/**
 * The caller's own reservations: of the statuses given (all when none), overlapping [from, to) when given
 * (ending after `from`, starting before `to`). Pages count from 0, at most 50 each.
 */
export interface ReservationSearch {
  readonly statuses: readonly ReservationStatus[];
  readonly from?: string;
  readonly to?: string;
  readonly page: number;
  readonly size: number;
  readonly sort: ReservationSort;
}

export function listMyReservations(
  search: ReservationSearch,
  signal?: AbortSignal,
): Promise<Page<Reservation>> {
  return apiRequest<Page<Reservation>>('/reservations/my', {
    query: {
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

export function getReservation(id: number, signal?: AbortSignal): Promise<Reservation> {
  return apiRequest<Reservation>(`/reservations/${encodeURIComponent(String(id))}`, { signal });
}

/** Books a seat. PostgreSQL decides: two requests for the same seat and time can never both succeed. */
export function createReservation(request: CreateReservationRequest): Promise<Reservation> {
  return apiRequest<Reservation>('/reservations', {
    method: 'POST',
    body: { seatId: request.seatId, startTime: request.startTime, endTime: request.endTime },
  });
}

/** Cancels a confirmed reservation (until the cutoff before its start). It stays in the history as CANCELLED. */
export function cancelReservation(id: number): Promise<Reservation> {
  return apiRequest<Reservation>(`/reservations/${encodeURIComponent(String(id))}`, { method: 'DELETE' });
}

/** Checks in to a confirmed reservation, within its check-in window. */
export function checkInReservation(id: number): Promise<Reservation> {
  return apiRequest<Reservation>(`/reservations/${encodeURIComponent(String(id))}/check-in`, {
    method: 'POST',
  });
}
