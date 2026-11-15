import { Temporal } from 'temporal-polyfill';

/**
 * Display formatting. Times are always shown in the library's time zone, with its abbreviation (PST, PDT),
 * whatever the browser's own zone: a reservation is at the library, not wherever the student is.
 */
const LOCALE = 'en-US';

/** "Fri, Nov 20" */
export function formatShortDate(date: Temporal.PlainDate): string {
  return date.toLocaleString(LOCALE, { weekday: 'short', month: 'short', day: 'numeric' });
}

/** "Friday, November 20, 2026" */
export function formatLongDate(date: Temporal.PlainDate): string {
  return date.toLocaleString(LOCALE, { weekday: 'long', month: 'long', day: 'numeric', year: 'numeric' });
}

/** "10:00 AM" */
export function formatTime(time: Temporal.ZonedDateTime): string {
  return time.toLocaleString(LOCALE, { hour: 'numeric', minute: '2-digit' });
}

/** A wall-clock time such as an opening hour: "8:00 AM". */
export function formatPlainTime(time: Temporal.PlainTime): string {
  return time.toLocaleString(LOCALE, { hour: 'numeric', minute: '2-digit' });
}

/** The time zone's abbreviation at that moment: "PST", or "PDT" in summer. */
export function zoneAbbreviation(time: Temporal.ZonedDateTime): string {
  const parts = new Intl.DateTimeFormat(LOCALE, {
    timeZone: time.timeZoneId,
    timeZoneName: 'short',
  }).formatToParts(time.epochMilliseconds);
  return parts.find((part) => part.type === 'timeZoneName')?.value ?? time.offset;
}

/** "10:00 AM – 12:00 PM PST" */
export function formatTimeRange(start: Temporal.ZonedDateTime, end: Temporal.ZonedDateTime): string {
  return `${formatTime(start)} – ${formatTime(end)} ${zoneAbbreviation(start)}`;
}

/** "Fri, Nov 20 · 10:00 AM – 12:00 PM PST" */
export function formatInterval(start: Temporal.ZonedDateTime, end: Temporal.ZonedDateTime): string {
  return `${formatShortDate(start.toPlainDate())} · ${formatTimeRange(start, end)}`;
}

/** "Nov 15, 2026, 9:31 AM PST" */
export function formatDateTime(time: Temporal.ZonedDateTime): string {
  const text = time.toLocaleString(LOCALE, {
    month: 'short',
    day: 'numeric',
    year: 'numeric',
    hour: 'numeric',
    minute: '2-digit',
  });
  return `${text} ${zoneAbbreviation(time)}`;
}

/** "Today", "Tomorrow", or "Mon, Nov 17". */
export function relativeDateLabel(date: Temporal.PlainDate, today: Temporal.PlainDate): string {
  const days = today.until(date, { largestUnit: 'days' }).days;
  if (days === 0) {
    return 'Today';
  }
  if (days === 1) {
    return 'Tomorrow';
  }
  return formatShortDate(date);
}
