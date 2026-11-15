import { Temporal } from 'temporal-polyfill';
import { bookingRules, type BookingRules } from '../config';

/**
 * Time in the library's time zone, with Temporal: dates, wall-clock times and instants are distinct
 * types, and nothing depends on the browser's own time zone. The rules mirror the backend's
 * BookingPolicy, for guidance only; the server decides.
 *
 * A local date and time becomes an instant as Java's ZonedDateTime.of makes it (Temporal's "compatible"
 * disambiguation): a time skipped by the spring-forward change moves forward by the gap, and a time that
 * occurs twice in the fall-back change takes the earlier offset. Durations are elapsed time, so on those
 * two days an interval's wall-clock length differs from its duration, as on the server.
 */

/** Now. Temporal reads Date.now(), so tests can set the clock. */
export function now(): Temporal.Instant {
  return Temporal.Now.instant();
}

export function todayInLibrary(at: Temporal.Instant, rules: BookingRules = bookingRules): Temporal.PlainDate {
  return at.toZonedDateTimeISO(rules.timeZone).toPlainDate();
}

/** The dates a reservation can start on: today through the horizon's last day, in the library's time zone. */
export function bookableDates(
  at: Temporal.Instant,
  rules: BookingRules = bookingRules,
): Temporal.PlainDate[] {
  const today = todayInLibrary(at, rules);
  return Array.from({ length: rules.horizonDays + 1 }, (_, day) => today.add({ days: day }));
}

/** An API local time ("08:00:00", "08:00") as a wall-clock time. */
export function parseLocalTime(text: string): Temporal.PlainTime {
  return Temporal.PlainTime.from(text);
}

function minuteOfDay(time: Temporal.PlainTime): number {
  return time.hour * 60 + time.minute;
}

function timeAt(minute: number): Temporal.PlainTime {
  return new Temporal.PlainTime(Math.floor(minute / 60), minute % 60);
}

/**
 * The start times on the slot grid within a room's opening hours: from the first grid time at or after it
 * opens to the last one that leaves a whole slot before it closes.
 */
export function startTimes(
  opensAt: Temporal.PlainTime,
  closesAt: Temporal.PlainTime,
  rules: BookingRules = bookingRules,
): Temporal.PlainTime[] {
  const slot = rules.slotMinutes;
  const first = Math.ceil(minuteOfDay(opensAt) / slot) * slot;
  const close = minuteOfDay(closesAt);
  const times: Temporal.PlainTime[] = [];
  for (let minute = first; minute + slot <= close; minute += slot) {
    times.push(timeAt(minute));
  }
  return times;
}

/** The durations a reservation can have, in minutes: one slot to the longest allowed, a slot apart. */
export function durations(rules: BookingRules = bookingRules): number[] {
  const options: number[] = [];
  for (let minutes = rules.slotMinutes; minutes <= rules.maxDurationMinutes; minutes += rules.slotMinutes) {
    options.push(minutes);
  }
  return options;
}

/** The instant at a local date and time in the library's time zone (see the comment above). */
export function atLibraryTime(
  date: Temporal.PlainDate,
  time: Temporal.PlainTime,
  rules: BookingRules = bookingRules,
): Temporal.ZonedDateTime {
  return date.toZonedDateTime({ timeZone: rules.timeZone, plainTime: time });
}

export interface BookingInterval {
  readonly start: Temporal.ZonedDateTime;
  readonly end: Temporal.ZonedDateTime;
}

/** A reservation starting at a local date and time, lasting so many elapsed minutes. */
export function intervalFrom(
  date: Temporal.PlainDate,
  startTime: Temporal.PlainTime,
  durationMinutes: number,
  rules: BookingRules = bookingRules,
): BookingInterval {
  const start = atLibraryTime(date, startTime, rules);
  return { start, end: start.add({ minutes: durationMinutes }) };
}

export interface OpeningHours {
  readonly opensAt: Temporal.PlainTime;
  readonly closesAt: Temporal.PlainTime;
}

export type IntervalProblemCode =
  | 'INVALID_TIME_RANGE'
  | 'RESERVATION_TOO_LONG'
  | 'START_TIME_IN_PAST'
  | 'BEYOND_BOOKING_HORIZON'
  | 'OUTSIDE_OPENING_HOURS';

export interface IntervalProblem {
  readonly code: IntervalProblemCode;
  readonly message: string;
}

function onSlotGrid(time: Temporal.ZonedDateTime, rules: BookingRules): boolean {
  return (
    time.second === 0 && time.millisecond === 0 && minuteOfDay(time.toPlainTime()) % rules.slotMinutes === 0
  );
}

/** The latest instant a reservation may start at: the same local time, the horizon's days later. */
export function latestStart(
  at: Temporal.Instant,
  rules: BookingRules = bookingRules,
): Temporal.ZonedDateTime {
  return at.toZonedDateTimeISO(rules.timeZone).add({ days: rules.horizonDays });
}

/**
 * The first rule this interval breaks, checked in the server's order (BookingPolicy.checkInterval, then
 * checkOpeningHours), with the server's codes; null when it breaks none. For guidance: the server decides.
 */
export function intervalProblem(
  interval: BookingInterval,
  hours: OpeningHours,
  at: Temporal.Instant,
  rules: BookingRules = bookingRules,
): IntervalProblem | null {
  const { start, end } = interval;
  if (Temporal.ZonedDateTime.compare(end, start) <= 0) {
    return { code: 'INVALID_TIME_RANGE', message: 'The end must be after the start.' };
  }
  if (!onSlotGrid(start, rules) || !onSlotGrid(end, rules)) {
    return {
      code: 'INVALID_TIME_RANGE',
      message: `Reservations start and end on the ${rules.slotMinutes}-minute grid.`,
    };
  }
  const minutes = start.until(end, { largestUnit: 'minutes' }).minutes;
  if (minutes > rules.maxDurationMinutes) {
    return {
      code: 'RESERVATION_TOO_LONG',
      message: `A reservation may last at most ${describeMinutes(rules.maxDurationMinutes)}.`,
    };
  }
  if (Temporal.Instant.compare(start.toInstant(), at) < 0) {
    return { code: 'START_TIME_IN_PAST', message: 'This time has already started. Choose a later one.' };
  }
  if (Temporal.ZonedDateTime.compare(start, latestStart(at, rules)) > 0) {
    return {
      code: 'BEYOND_BOOKING_HORIZON',
      message: `Reservations open ${rules.horizonDays} days ahead, to the minute. Choose an earlier time.`,
    };
  }
  const sameDay = Temporal.PlainDate.compare(start.toPlainDate(), end.toPlainDate()) === 0;
  if (
    !sameDay ||
    Temporal.PlainTime.compare(start.toPlainTime(), hours.opensAt) < 0 ||
    Temporal.PlainTime.compare(end.toPlainTime(), hours.closesAt) > 0
  ) {
    return {
      code: 'OUTSIDE_OPENING_HOURS',
      message: 'The reservation must lie within the room’s opening hours on a single day.',
    };
  }
  return null;
}

/** "1 hour 30 minutes", "30 minutes", "4 hours". */
export function describeMinutes(total: number): string {
  const hours = Math.floor(total / 60);
  const minutes = total % 60;
  const hourText = hours === 0 ? '' : `${hours} ${hours === 1 ? 'hour' : 'hours'}`;
  const minuteText = minutes === 0 ? '' : `${minutes} ${minutes === 1 ? 'minute' : 'minutes'}`;
  return [hourText, minuteText].filter((part) => part !== '').join(' ') || '0 minutes';
}

/** An instant as the API expects it: ISO-8601 with an explicit offset, no zone name, whole seconds. */
export function toApiTimestamp(time: Temporal.ZonedDateTime): string {
  return time.toString({ timeZoneName: 'never', smallestUnit: 'second' });
}

/** An API instant ("2026-11-20T18:00:00Z") in the library's time zone. */
export function fromApiInstant(text: string, rules: BookingRules = bookingRules): Temporal.ZonedDateTime {
  return Temporal.Instant.from(text).toZonedDateTimeISO(rules.timeZone);
}
