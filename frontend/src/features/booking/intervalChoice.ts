import { Temporal } from 'temporal-polyfill';
import { bookingRules, type BookingRules } from '../../config';
import { formatPlainTime, formatTime, relativeDateLabel } from '../../time/format';
import {
  atLibraryTime,
  bookableDates,
  describeMinutes,
  durations,
  intervalFrom,
  intervalProblem,
  latestStart,
  startTimes,
  todayInLibrary,
  type BookingInterval,
  type IntervalProblem,
  type OpeningHours,
} from '../../time/libraryTime';
import type { Option } from './IntervalPicker';

export interface RequestedInterval {
  /** "2026-11-20" */
  readonly date: string | null;
  /** "10:00" */
  readonly start: string | null;
  /** Minutes, as text from the URL. */
  readonly duration: string | null;
}

export interface IntervalChoice {
  readonly dateOptions: Option<string>[];
  readonly startOptions: Option<string>[];
  readonly durationOptions: Option<number>[];
  readonly date: string;
  readonly start: string;
  readonly duration: number;
  /** The interval chosen, or null when the date has no times left. */
  readonly interval: BookingInterval | null;
  /** What the server would refuse about it (time passing since the page opened, say), or null. */
  readonly problem: IntervalProblem | null;
}

const PREFERRED_DURATION = 60;

function hhmm(time: Temporal.PlainTime): string {
  return time.toString({ smallestUnit: 'minute' });
}

/**
 * The choices a student can make for a room, now: the dates the horizon allows; on the chosen date, the
 * start times on the slot grid within the opening hours that haven't passed and aren't beyond the horizon
 * (and not removed by a daylight-saving change); for the chosen start, the lengths the rules allow. The
 * request (from the URL) is honoured where it's still valid; otherwise the first valid choice is taken.
 */
export function chooseInterval(
  requested: RequestedInterval,
  hours: OpeningHours,
  now: Temporal.Instant,
  rules: BookingRules = bookingRules,
): IntervalChoice {
  const today = todayInLibrary(now, rules);
  const latest = latestStart(now, rules);
  const grid = startTimes(hours.opensAt, hours.closesAt, rules);
  const startsOn = (date: Temporal.PlainDate) =>
    grid.filter((time) => {
      const at = atLibraryTime(date, time, rules);
      return (
        at.toPlainTime().equals(time) &&
        Temporal.Instant.compare(at.toInstant(), now) >= 0 &&
        Temporal.ZonedDateTime.compare(at, latest) <= 0
      );
    });

  const dateOptions = bookableDates(now, rules).map((date) => {
    const open = startsOn(date).length > 0;
    return {
      value: date.toString(),
      label: `${relativeDateLabel(date, today)}${open ? '' : ' (no times left)'}`,
      disabled: !open,
    };
  });
  const firstOpen = dateOptions.find((option) => !option.disabled)?.value ?? today.toString();
  const date =
    dateOptions.find((option) => option.value === requested.date && !option.disabled)?.value ?? firstOpen;
  const plainDate = Temporal.PlainDate.from(date);

  const startOptions = startsOn(plainDate).map((time) => ({
    value: hhmm(time),
    label: formatPlainTime(time),
  }));
  const start =
    startOptions.find((option) => option.value === requested.start)?.value ?? startOptions[0]?.value;
  if (start === undefined) {
    return {
      dateOptions,
      startOptions,
      durationOptions: [],
      date,
      start: '',
      duration: 0,
      interval: null,
      problem: null,
    };
  }

  const startTime = Temporal.PlainTime.from(start);
  const durationOptions = durations(rules).flatMap((minutes) => {
    const interval = intervalFrom(plainDate, startTime, minutes, rules);
    return intervalProblem(interval, hours, now, rules) === null
      ? [{ value: minutes, label: `${describeMinutes(minutes)} · until ${formatTime(interval.end)}` }]
      : [];
  });
  const wanted = Number(requested.duration);
  const duration =
    durationOptions.find((option) => option.value === wanted)?.value ??
    durationOptions.find((option) => option.value === PREFERRED_DURATION)?.value ??
    durationOptions[0]?.value ??
    rules.slotMinutes;
  const interval = intervalFrom(plainDate, startTime, duration, rules);
  return {
    dateOptions,
    startOptions,
    durationOptions,
    date,
    start,
    duration,
    interval,
    problem: intervalProblem(interval, hours, now, rules),
  };
}
