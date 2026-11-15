/**
 * The booking rules, mirrored from the backend's `studyroom.booking.*` settings (application.yml) so the app
 * can guide students: which dates and times to offer, when cancelling or checking in is possible. Guidance
 * only: the backend checks every request and has the final word, and its answer is what the app shows.
 * Keep these equal to the backend's settings (see frontend/.env.example).
 */
export interface BookingRules {
  /** The library's time zone: opening hours and the slot grid are wall-clock times in it. */
  readonly timeZone: string;
  /** Reservations start and end on this grid of local time, in minutes. */
  readonly slotMinutes: number;
  /** The longest reservation, in elapsed minutes. */
  readonly maxDurationMinutes: number;
  /** How many calendar days ahead a reservation may start, at the same local time. */
  readonly horizonDays: number;
  /** How many reservations that haven't ended a student may hold at once. */
  readonly maxActiveReservations: number;
  /** A student can cancel until this many minutes before the start, exclusive. */
  readonly cancellationCutoffMinutes: number;
  /** Check-in opens this many minutes before the start... */
  readonly checkInOpensBeforeMinutes: number;
  /** ...and closes this many minutes after it (never after the end). */
  readonly checkInClosesAfterMinutes: number;
}

const DEFAULT_TIME_ZONE = 'America/Los_Angeles';

function wholeNumber(value: string | undefined, fallback: number, name: string): number {
  if (value === undefined || value.trim() === '') {
    return fallback;
  }
  const parsed = Number(value);
  if (!Number.isInteger(parsed) || parsed < 0) {
    throw new Error(`${name} must be a whole, non-negative number, not "${value}"`);
  }
  return parsed;
}

function timeZone(value: string | undefined): string {
  const zone = value === undefined || value.trim() === '' ? DEFAULT_TIME_ZONE : value.trim();
  // Throws a RangeError for a zone the browser doesn't know, at startup rather than at the first booking.
  new Intl.DateTimeFormat('en-US', { timeZone: zone });
  return zone;
}

export function readBookingRules(env: ImportMetaEnv): BookingRules {
  const rules: BookingRules = {
    timeZone: timeZone(env.VITE_LIBRARY_TIME_ZONE),
    slotMinutes: wholeNumber(env.VITE_BOOKING_SLOT_MINUTES, 30, 'VITE_BOOKING_SLOT_MINUTES'),
    maxDurationMinutes: wholeNumber(
      env.VITE_BOOKING_MAX_DURATION_MINUTES,
      240,
      'VITE_BOOKING_MAX_DURATION_MINUTES',
    ),
    horizonDays: wholeNumber(env.VITE_BOOKING_HORIZON_DAYS, 7, 'VITE_BOOKING_HORIZON_DAYS'),
    maxActiveReservations: wholeNumber(
      env.VITE_BOOKING_MAX_ACTIVE_RESERVATIONS,
      3,
      'VITE_BOOKING_MAX_ACTIVE_RESERVATIONS',
    ),
    cancellationCutoffMinutes: wholeNumber(
      env.VITE_BOOKING_CANCELLATION_CUTOFF_MINUTES,
      15,
      'VITE_BOOKING_CANCELLATION_CUTOFF_MINUTES',
    ),
    checkInOpensBeforeMinutes: wholeNumber(
      env.VITE_CHECK_IN_OPENS_BEFORE_MINUTES,
      15,
      'VITE_CHECK_IN_OPENS_BEFORE_MINUTES',
    ),
    checkInClosesAfterMinutes: wholeNumber(
      env.VITE_CHECK_IN_CLOSES_AFTER_MINUTES,
      15,
      'VITE_CHECK_IN_CLOSES_AFTER_MINUTES',
    ),
  };
  if (rules.slotMinutes === 0 || 1440 % rules.slotMinutes !== 0) {
    throw new Error('VITE_BOOKING_SLOT_MINUTES must divide a day evenly, such as 15 or 30');
  }
  if (rules.maxDurationMinutes < rules.slotMinutes || rules.maxDurationMinutes % rules.slotMinutes !== 0) {
    throw new Error('VITE_BOOKING_MAX_DURATION_MINUTES must be a whole number of slots');
  }
  return Object.freeze(rules);
}

export const bookingRules: BookingRules = readBookingRules(import.meta.env);

/** The API's base path, on the page's own origin (the development proxy forwards it to Spring Boot). */
export const apiBaseUrl: string = (() => {
  const configured = import.meta.env.VITE_API_BASE_URL;
  const base = configured === undefined || configured.trim() === '' ? '/api/v1' : configured.trim();
  return base.endsWith('/') ? base.slice(0, -1) : base;
})();
