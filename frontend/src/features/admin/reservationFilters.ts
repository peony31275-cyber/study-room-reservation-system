import { Temporal } from 'temporal-polyfill';
import type { AdminReservationSearch } from '../../api/admin';
import type { ReservationSort } from '../../api/reservations';
import { RESERVATION_STATUSES, type ReservationStatus } from '../../api/types';
import { bookingRules } from '../../config';
import { atLibraryTime, toApiTimestamp, todayInLibrary } from '../../time/libraryTime';

/** The time window: any, not ended yet (from now), today (the library's date), or between two dates. */
export type WhenFilter = 'any' | 'upcoming' | 'today' | 'range';

export const WHEN_FILTERS: readonly { value: WhenFilter; label: string }[] = [
  { value: 'any', label: 'Any time' },
  { value: 'upcoming', label: 'Not ended yet' },
  { value: 'today', label: 'Today' },
  { value: 'range', label: 'Between dates' },
];

export const ADMIN_RESERVATION_SORTS: readonly { value: ReservationSort; label: string }[] = [
  { value: 'startTime,desc', label: 'Latest start first' },
  { value: 'startTime,asc', label: 'Earliest start first' },
  { value: 'createdAt,desc', label: 'Most recently booked' },
];

export const ADMIN_RESERVATION_PAGE_SIZE = 20;

/** The reservation search as the page's URL holds it. */
export interface AdminReservationFilters {
  readonly statuses: readonly ReservationStatus[];
  readonly roomId?: number;
  readonly seatId?: number;
  readonly userId?: number;
  readonly when: WhenFilter;
  /** "2026-11-20", library dates, for `range`. */
  readonly fromDate?: string;
  readonly toDate?: string;
  readonly sort: ReservationSort;
  readonly page: number;
}

function positiveId(text: string | null): number | undefined {
  if (text === null || !/^\d{1,15}$/.test(text)) {
    return undefined;
  }
  const value = Number(text);
  return value > 0 ? value : undefined;
}

function plainDate(text: string | null): string | undefined {
  if (text === null || !/^\d{4}-\d{2}-\d{2}$/.test(text)) {
    return undefined;
  }
  try {
    return Temporal.PlainDate.from(text, { overflow: 'reject' }).toString();
  } catch {
    return undefined;
  }
}

/** The filters from the URL. Anything the backend would refuse is dropped, never sent. */
export function filtersFromParams(params: URLSearchParams): AdminReservationFilters {
  const when = params.get('when');
  const sort = params.get('sort');
  const page = params.get('page');
  return {
    statuses: RESERVATION_STATUSES.filter((status) => params.getAll('status').includes(status)),
    roomId: positiveId(params.get('roomId')),
    seatId: positiveId(params.get('seatId')),
    userId: positiveId(params.get('userId')),
    when: WHEN_FILTERS.some((item) => item.value === when) ? (when as WhenFilter) : 'any',
    fromDate: plainDate(params.get('fromDate')),
    toDate: plainDate(params.get('toDate')),
    sort: ADMIN_RESERVATION_SORTS.find((item) => item.value === sort)?.value ?? 'startTime,desc',
    page: page !== null && /^\d{1,5}$/.test(page) ? Math.min(Number(page), 10_000) : 0,
  };
}

/** The URL for some filters; defaults are left out. */
export function filtersToParams(filters: AdminReservationFilters): URLSearchParams {
  const params = new URLSearchParams();
  for (const status of filters.statuses) {
    params.append('status', status);
  }
  if (filters.roomId !== undefined) {
    params.set('roomId', String(filters.roomId));
  }
  if (filters.seatId !== undefined && filters.roomId !== undefined) {
    params.set('seatId', String(filters.seatId));
  }
  if (filters.userId !== undefined) {
    params.set('userId', String(filters.userId));
  }
  if (filters.when !== 'any') {
    params.set('when', filters.when);
  }
  if (filters.when === 'range' && filters.fromDate !== undefined) {
    params.set('fromDate', filters.fromDate);
  }
  if (filters.when === 'range' && filters.toDate !== undefined) {
    params.set('toDate', filters.toDate);
  }
  if (filters.sort !== 'startTime,desc') {
    params.set('sort', filters.sort);
  }
  if (filters.page > 0) {
    params.set('page', String(filters.page));
  }
  return params;
}

export function hasReservationFilters(filters: AdminReservationFilters): boolean {
  return (
    filters.statuses.length > 0 ||
    filters.roomId !== undefined ||
    filters.userId !== undefined ||
    filters.when !== 'any'
  );
}

function startOf(date: Temporal.PlainDate): string {
  return toApiTimestamp(atLibraryTime(date, new Temporal.PlainTime(0, 0)));
}

/**
 * The API's search for some filters, with "now" and "today" in the library's time zone. A date range whose
 * end comes before its start is no search at all: the page says so instead of asking.
 */
export function searchOf(
  filters: AdminReservationFilters,
  now: Temporal.Instant,
): { readonly search: AdminReservationSearch | null; readonly problem: string | null } {
  let from: string | undefined;
  let to: string | undefined;
  if (filters.when === 'upcoming') {
    from = toApiTimestamp(now.toZonedDateTimeISO(bookingRules.timeZone));
  } else if (filters.when === 'today') {
    const today = todayInLibrary(now);
    from = startOf(today);
    to = startOf(today.add({ days: 1 }));
  } else if (filters.when === 'range') {
    const first = filters.fromDate === undefined ? undefined : Temporal.PlainDate.from(filters.fromDate);
    const last = filters.toDate === undefined ? undefined : Temporal.PlainDate.from(filters.toDate);
    if (first !== undefined && last !== undefined && Temporal.PlainDate.compare(last, first) < 0) {
      return { search: null, problem: 'The end date is before the start date.' };
    }
    from = first === undefined ? undefined : startOf(first);
    to = last === undefined ? undefined : startOf(last.add({ days: 1 }));
  }
  return {
    search: {
      statuses: filters.statuses,
      roomId: filters.roomId,
      seatId: filters.roomId === undefined ? undefined : filters.seatId,
      userId: filters.userId,
      from,
      to,
      page: filters.page,
      size: ADMIN_RESERVATION_PAGE_SIZE,
      sort: filters.sort,
    },
    problem: null,
  };
}
