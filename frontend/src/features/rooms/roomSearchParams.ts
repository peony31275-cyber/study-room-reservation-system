import { ROOM_SORT_FIELDS, type RoomSearch, type RoomSort } from '../../api/rooms';
import { AMENITIES, ROOM_TYPES, type Amenity, type RoomType } from '../../api/types';

export const DEFAULT_ROOM_SORT: RoomSort = 'code,asc';
export const ROOM_PAGE_SIZES = [10, 20, 50] as const;
const DEFAULT_PAGE_SIZE = 10;
const MAX_PAGE = 10_000;

function wholeNumber(text: string | null, min: number, max: number): number | undefined {
  if (text === null || !/^-?\d+$/.test(text.trim())) {
    return undefined;
  }
  const value = Number(text.trim());
  return value >= min && value <= max ? value : undefined;
}

function isSort(text: string | null): text is RoomSort {
  if (text === null) {
    return false;
  }
  const [field, direction] = text.split(',');
  return (
    (ROOM_SORT_FIELDS as readonly string[]).includes(field ?? '') &&
    (direction === 'asc' || direction === 'desc')
  );
}

/**
 * The room search from the page's URL: filters, sort and page survive a reload and can be shared. Values
 * the backend would refuse are dropped rather than sent.
 */
export function roomSearchFromParams(params: URLSearchParams): RoomSearch {
  const type = params.get('type');
  const size = wholeNumber(params.get('size'), 1, 50);
  const sort = params.get('sort');
  return {
    floor: wholeNumber(params.get('floor'), -32_768, 32_767),
    type: (ROOM_TYPES as readonly string[]).includes(type ?? '') ? (type as RoomType) : undefined,
    amenities: params
      .getAll('amenity')
      .filter((amenity): amenity is Amenity => (AMENITIES as readonly string[]).includes(amenity)),
    minSeats: wholeNumber(params.get('minSeats'), 0, 100_000),
    page: wholeNumber(params.get('page'), 0, MAX_PAGE) ?? 0,
    size:
      size !== undefined && (ROOM_PAGE_SIZES as readonly number[]).includes(size) ? size : DEFAULT_PAGE_SIZE,
    sort: isSort(sort) ? sort : DEFAULT_ROOM_SORT,
  };
}

/** The URL for a search; defaults are left out, so plain /rooms stays plain. */
export function roomSearchToParams(search: RoomSearch): URLSearchParams {
  const params = new URLSearchParams();
  if (search.floor !== undefined) {
    params.set('floor', String(search.floor));
  }
  if (search.type !== undefined) {
    params.set('type', search.type);
  }
  for (const amenity of search.amenities) {
    params.append('amenity', amenity);
  }
  if (search.minSeats !== undefined) {
    params.set('minSeats', String(search.minSeats));
  }
  if (search.sort !== DEFAULT_ROOM_SORT) {
    params.set('sort', search.sort);
  }
  if (search.size !== DEFAULT_PAGE_SIZE) {
    params.set('size', String(search.size));
  }
  if (search.page > 0) {
    params.set('page', String(search.page));
  }
  return params;
}

export function hasRoomFilters(search: RoomSearch): boolean {
  return (
    search.floor !== undefined ||
    search.type !== undefined ||
    search.amenities.length > 0 ||
    search.minSeats !== undefined
  );
}
