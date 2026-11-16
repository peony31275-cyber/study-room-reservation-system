import type { AdminRoomSearch } from '../../api/admin';
import { hasRoomFilters, roomSearchFromParams, roomSearchToParams } from '../rooms/roomSearchParams';

export type RoomStatusFilter = 'all' | 'active' | 'inactive';

/**
 * The admin room search from the page's URL: the student search's filters, sorting and paging (validated
 * the same way), plus `status` for active or inactive rooms.
 */
export function adminRoomSearchFromParams(params: URLSearchParams): AdminRoomSearch {
  const status = params.get('status');
  return {
    ...roomSearchFromParams(params),
    active: status === 'active' ? true : status === 'inactive' ? false : undefined,
  };
}

/** The URL for a search; defaults are left out. */
export function adminRoomSearchToParams(search: AdminRoomSearch): URLSearchParams {
  const params = new URLSearchParams();
  if (search.active !== undefined) {
    params.set('status', search.active ? 'active' : 'inactive');
  }
  for (const [key, value] of roomSearchToParams(search)) {
    params.append(key, value);
  }
  return params;
}

export function hasAdminRoomFilters(search: AdminRoomSearch): boolean {
  return search.active !== undefined || hasRoomFilters(search);
}

export function statusFilterOf(search: AdminRoomSearch): RoomStatusFilter {
  return search.active === undefined ? 'all' : search.active ? 'active' : 'inactive';
}
