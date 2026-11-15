import { Temporal } from 'temporal-polyfill';
import { describe, expect, it } from 'vitest';
import {
  atLibraryTime,
  bookableDates,
  describeMinutes,
  durations,
  fromApiInstant,
  intervalFrom,
  intervalProblem,
  latestStart,
  startTimes,
  toApiTimestamp,
  todayInLibrary,
} from './libraryTime';

const date = (text: string) => Temporal.PlainDate.from(text);
const time = (text: string) => Temporal.PlainTime.from(text);
const instant = (text: string) => Temporal.Instant.from(text);
const HOURS = { opensAt: time('08:00'), closesAt: time('22:00') };
// Monday 16 November 2026, 09:00 in Los Angeles.
const NOW = instant('2026-11-16T17:00:00Z');

describe('the library’s calendar', () => {
  it('counts days in the library’s time zone, not the browser’s', () => {
    // 22:30 in Los Angeles is already the next day in Tokyo, where the tests run.
    const lateEvening = instant('2026-11-17T06:30:00Z');
    expect(todayInLibrary(lateEvening).toString()).toBe('2026-11-16');
  });

  it('offers today and the seven days of the horizon', () => {
    expect(bookableDates(NOW).map(String)).toEqual([
      '2026-11-16',
      '2026-11-17',
      '2026-11-18',
      '2026-11-19',
      '2026-11-20',
      '2026-11-21',
      '2026-11-22',
      '2026-11-23',
    ]);
  });
});

describe('start times and durations', () => {
  it('lists the 30-minute grid within the opening hours, leaving a whole slot before closing', () => {
    const times = startTimes(time('08:00'), time('22:00')).map(String);
    expect(times[0]).toBe('08:00:00');
    expect(times.at(-1)).toBe('21:30:00');
    expect(times).toHaveLength(28);
  });

  it('rounds an opening off the grid up to the next slot', () => {
    expect(startTimes(time('07:45'), time('09:00')).map(String)).toEqual(['08:00:00', '08:30:00']);
  });

  it('offers half an hour to four hours', () => {
    expect(durations()).toEqual([30, 60, 90, 120, 150, 180, 210, 240]);
    expect(describeMinutes(90)).toBe('1 hour 30 minutes');
    expect(describeMinutes(240)).toBe('4 hours');
  });
});

describe('instants for the API', () => {
  it('sends the library’s offset: -08:00 in winter, -07:00 in summer', () => {
    expect(toApiTimestamp(atLibraryTime(date('2026-11-20'), time('10:00')))).toBe(
      '2026-11-20T10:00:00-08:00',
    );
    expect(toApiTimestamp(atLibraryTime(date('2026-07-01'), time('10:00')))).toBe(
      '2026-07-01T10:00:00-07:00',
    );
  });

  it('moves a time skipped by the spring-forward change later by the gap, as Java does', () => {
    expect(toApiTimestamp(atLibraryTime(date('2026-03-08'), time('02:30')))).toBe(
      '2026-03-08T03:30:00-07:00',
    );
  });

  it('takes the earlier offset for a time repeated by the fall-back change, as Java does', () => {
    expect(toApiTimestamp(atLibraryTime(date('2026-11-01'), time('01:30')))).toBe(
      '2026-11-01T01:30:00-07:00',
    );
  });

  it('reads the API’s UTC instants into library time', () => {
    expect(fromApiInstant('2026-11-20T18:00:00Z').toString()).toBe(
      '2026-11-20T10:00:00-08:00[America/Los_Angeles]',
    );
  });

  it('measures a reservation in elapsed time across a daylight-saving change', () => {
    const night = intervalFrom(date('2026-03-08'), time('00:00'), 240);
    expect(night.end.toPlainTime().toString()).toBe('05:00:00');
  });
});

describe('the booking rules, in the server’s order', () => {
  const at = (day: string, start: string, minutes: number) => intervalFrom(date(day), time(start), minutes);

  it('accepts a valid interval', () => {
    expect(intervalProblem(at('2026-11-20', '10:00', 120), HOURS, NOW)).toBeNull();
  });

  it('refuses an end that isn’t after the start', () => {
    const start = atLibraryTime(date('2026-11-20'), time('10:00'));
    expect(intervalProblem({ start, end: start }, HOURS, NOW)?.code).toBe('INVALID_TIME_RANGE');
  });

  it('refuses times off the slot grid', () => {
    expect(intervalProblem(at('2026-11-20', '10:15', 60), HOURS, NOW)?.code).toBe('INVALID_TIME_RANGE');
  });

  it('refuses more than four hours', () => {
    expect(intervalProblem(at('2026-11-20', '10:00', 270), HOURS, NOW)?.code).toBe('RESERVATION_TOO_LONG');
  });

  it('refuses a start in the past, but not one that is exactly now', () => {
    expect(intervalProblem(at('2026-11-16', '08:30', 60), HOURS, NOW)?.code).toBe('START_TIME_IN_PAST');
    expect(intervalProblem(at('2026-11-16', '09:00', 60), HOURS, NOW)).toBeNull();
  });

  it('allows a start up to the same local time seven days later, not a minute after', () => {
    expect(latestStart(NOW).toString()).toBe('2026-11-23T09:00:00-08:00[America/Los_Angeles]');
    expect(intervalProblem(at('2026-11-23', '09:00', 60), HOURS, NOW)).toBeNull();
    expect(intervalProblem(at('2026-11-23', '09:30', 60), HOURS, NOW)?.code).toBe('BEYOND_BOOKING_HORIZON');
  });

  it('counts the horizon in calendar days across the fall-back change', () => {
    // 10:00 PDT on Oct 30 plus seven calendar days is 10:00 PST on Nov 6: 7 × 24 elapsed hours, plus one.
    const before = instant('2026-10-30T17:00:00Z');
    expect(latestStart(before).toString()).toBe('2026-11-06T10:00:00-08:00[America/Los_Angeles]');
  });

  it('refuses times outside the opening hours, or across midnight', () => {
    expect(intervalProblem(at('2026-11-20', '07:30', 60), HOURS, NOW)?.code).toBe('OUTSIDE_OPENING_HOURS');
    expect(intervalProblem(at('2026-11-20', '21:30', 60), HOURS, NOW)?.code).toBe('OUTSIDE_OPENING_HOURS');
    expect(
      intervalProblem(
        at('2026-11-20', '22:30', 120),
        { opensAt: time('00:00'), closesAt: time('23:59') },
        NOW,
      )?.code,
    ).toBe('OUTSIDE_OPENING_HOURS');
  });
});
