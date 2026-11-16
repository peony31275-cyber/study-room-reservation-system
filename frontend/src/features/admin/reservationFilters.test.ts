import { Temporal } from 'temporal-polyfill';
import { describe, expect, it } from 'vitest';
import { filtersFromParams, filtersToParams, searchOf } from './reservationFilters';

// Monday 16 November 2026, 09:00 in Los Angeles.
const NOW = Temporal.Instant.from('2026-11-16T17:00:00Z');

describe('the reservation filters in the URL', () => {
  it('keep what the backend accepts, and drop the rest', () => {
    const filters = filtersFromParams(
      new URLSearchParams(
        'status=CHECKED_IN&status=BOGUS&status=CONFIRMED&roomId=3&seatId=0&userId=abc&when=soon&sort=price&page=-1',
      ),
    );
    expect(filters).toEqual({
      statuses: ['CONFIRMED', 'CHECKED_IN'],
      roomId: 3,
      seatId: undefined,
      userId: undefined,
      when: 'any',
      fromDate: undefined,
      toDate: undefined,
      sort: 'startTime,desc',
      page: 0,
    });
  });

  it('write back only what differs from the defaults; a seat only with its room', () => {
    const params = filtersToParams({
      statuses: ['CANCELLED'],
      seatId: 101,
      when: 'range',
      fromDate: '2026-11-01',
      sort: 'startTime,desc',
      page: 0,
    });
    expect(params.toString()).toBe('status=CANCELLED&when=range&fromDate=2026-11-01');
  });

  it('refuse impossible dates', () => {
    expect(filtersFromParams(new URLSearchParams('when=range&fromDate=2026-02-30')).fromDate).toBeUndefined();
  });
});

describe('the search sent for the filters', () => {
  const base = { statuses: [], sort: 'startTime,desc' as const, page: 0 };

  it('“not ended yet” keeps the reservations ending after now', () => {
    expect(searchOf({ ...base, when: 'upcoming' }, NOW).search).toMatchObject({
      from: '2026-11-16T09:00:00-08:00',
      to: undefined,
    });
  });

  it('“today” is the library’s calendar day, whatever the browser’s zone', () => {
    const late = Temporal.Instant.from('2026-11-17T07:30:00Z'); // 23:30 on Monday in Los Angeles
    expect(searchOf({ ...base, when: 'today' }, late).search).toMatchObject({
      from: '2026-11-16T00:00:00-08:00',
      to: '2026-11-17T00:00:00-08:00',
    });
  });

  it('“today” on the day the clocks go back is 25 hours long', () => {
    const fallBack = Temporal.Instant.from('2026-11-01T18:00:00Z');
    expect(searchOf({ ...base, when: 'today' }, fallBack).search).toMatchObject({
      from: '2026-11-01T00:00:00-07:00',
      to: '2026-11-02T00:00:00-08:00',
    });
  });

  it('a date range covers both whole days, and refuses an end before its start', () => {
    expect(
      searchOf({ ...base, when: 'range', fromDate: '2026-11-20', toDate: '2026-11-21' }, NOW).search,
    ).toMatchObject({ from: '2026-11-20T00:00:00-08:00', to: '2026-11-22T00:00:00-08:00' });
    expect(searchOf({ ...base, when: 'range', fromDate: '2026-11-21', toDate: '2026-11-20' }, NOW)).toEqual({
      search: null,
      problem: 'The end date is before the start date.',
    });
  });

  it('pages 20 at a time', () => {
    expect(searchOf({ ...base, when: 'any', roomId: 1, seatId: 101, page: 2 }, NOW).search).toEqual({
      statuses: [],
      roomId: 1,
      seatId: 101,
      userId: undefined,
      from: undefined,
      to: undefined,
      page: 2,
      size: 20,
      sort: 'startTime,desc',
    });
  });
});
