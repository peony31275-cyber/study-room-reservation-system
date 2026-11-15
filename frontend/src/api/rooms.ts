import { apiRequest } from './client';
import type { Amenity, Page, RoomAvailability, RoomDetails, RoomSummary, RoomType, Seat } from './types';

export const ROOM_SORT_FIELDS = ['code', 'name', 'floor', 'type'] as const;
export type RoomSortField = (typeof ROOM_SORT_FIELDS)[number];
export type SortDirection = 'asc' | 'desc';
export type RoomSort = `${RoomSortField},${SortDirection}`;

/** The backend's room search: every filter given must hold. Pages count from 0, at most 50 rooms each. */
export interface RoomSearch {
  readonly floor?: number;
  readonly type?: RoomType;
  readonly amenities: readonly Amenity[];
  readonly minSeats?: number;
  readonly page: number;
  readonly size: number;
  readonly sort: RoomSort;
}

export function searchRooms(search: RoomSearch, signal?: AbortSignal): Promise<Page<RoomSummary>> {
  return apiRequest<Page<RoomSummary>>('/rooms', {
    query: {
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

export function getRoom(id: number, signal?: AbortSignal): Promise<RoomDetails> {
  return apiRequest<RoomDetails>(`/rooms/${encodeURIComponent(String(id))}`, { signal });
}

/** The room's active seats, in natural label order (A2 before A10). Says nothing about free seats. */
export function getRoomSeats(id: number, signal?: AbortSignal): Promise<Seat[]> {
  return apiRequest<Seat[]>(`/rooms/${encodeURIComponent(String(id))}/seats`, { signal });
}

/** The seats free for the whole interval. Informational: a seat listed can be taken a moment later. */
export function getAvailability(
  id: number,
  startTime: string,
  endTime: string,
  signal?: AbortSignal,
): Promise<RoomAvailability> {
  return apiRequest<RoomAvailability>(`/rooms/${encodeURIComponent(String(id))}/availability`, {
    query: { startTime, endTime },
    signal,
  });
}
