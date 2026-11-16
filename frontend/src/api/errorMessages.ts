import { bookingRules } from '../config';
import { describeMinutes } from '../time/libraryTime';
import { isApiError, NETWORK_ERROR } from './ApiError';

export interface ErrorDescription {
  readonly title: string;
  readonly message: string;
}

/**
 * Messages for the backend's error codes. The server's own `detail` is shown only where it's written for
 * the user and adds precise information (the exact check-in or horizon time); never for a 5xx, which says
 * nothing beyond "try again".
 */
const MESSAGES: Record<string, ErrorDescription> = {
  [NETWORK_ERROR]: {
    title: 'Can’t reach the server',
    message:
      'Check your connection and try again. If you were making a change, check whether it was saved before you try again.',
  },
  // The proxy's own answers (Nginx in the Docker deployment), when the application server can't be reached or
  // doesn't answer in time. A change may have been made in either case.
  BACKEND_UNAVAILABLE: {
    title: 'Server unavailable',
    message:
      'The application server can’t be reached right now, for example while it restarts. Try again shortly; if you were making a change, check whether it was saved first.',
  },
  BACKEND_TIMEOUT: {
    title: 'No answer in time',
    message:
      'The server didn’t answer in time. A change you were making may or may not have been saved: check before you try again.',
  },
  INVALID_CREDENTIALS: {
    title: 'Sign-in failed',
    message: 'The email or password is incorrect.',
  },
  AUTHENTICATION_REQUIRED: {
    title: 'Please sign in',
    message: 'Your session has ended. Sign in again to continue.',
  },
  INVALID_ACCESS_TOKEN: {
    title: 'Please sign in',
    message: 'Your session has ended. Sign in again to continue.',
  },
  ACCESS_DENIED: {
    title: 'Not allowed',
    message: 'Your account doesn’t have permission to do this.',
  },
  RESOURCE_NOT_FOUND: {
    title: 'Not found',
    message: 'It doesn’t exist, or it isn’t available to you.',
  },
  DUPLICATE_EMAIL: {
    title: 'Email already registered',
    message: 'An account with this email already exists. Sign in instead.',
  },
  SEAT_ALREADY_RESERVED: {
    title: 'Seat just taken',
    message: 'Someone else has reserved this seat for part of that time. Choose another seat or time.',
  },
  OVERLAPPING_RESERVATION: {
    title: 'You’re already booked then',
    message: 'You have another reservation that overlaps this time.',
  },
  RESERVATION_LIMIT_REACHED: {
    title: 'Reservation limit reached',
    message: `You can hold at most ${String(bookingRules.maxActiveReservations)} reservations that haven’t ended. Cancel one or wait until one ends.`,
  },
  RESERVATION_NOT_CANCELLABLE: {
    title: 'Can’t be cancelled',
    message: 'Only a confirmed reservation can be cancelled; this one’s status has changed.',
  },
  CANCELLATION_DEADLINE_PASSED: {
    title: 'Too late to cancel',
    message: `Cancellations close ${describeMinutes(bookingRules.cancellationCutoffMinutes)} before the start.`,
  },
  INVALID_STATUS_TRANSITION: {
    title: 'Can’t check in',
    message: 'Only a confirmed reservation can be checked in to; this one’s status has changed.',
  },
  OPTIMISTIC_LOCK_CONFLICT: {
    title: 'Changed in the meantime',
    message:
      'This reservation was changed at the same moment. Its current state is shown; try again if needed.',
  },
  TEMPORARILY_UNAVAILABLE: {
    title: 'Busy right now',
    message: 'The request couldn’t be completed and nothing was changed. Try again in a moment.',
  },
  SERVER_BUSY: {
    title: 'Busy right now',
    message: 'The server is handling many requests; nothing was changed. Try again in a moment.',
  },
  INVALID_TIME_RANGE: {
    title: 'Invalid time',
    message: `Reservations start and end on the ${String(bookingRules.slotMinutes)}-minute grid, the end after the start.`,
  },
  RESERVATION_TOO_LONG: {
    title: 'Too long',
    message: `A reservation may last at most ${describeMinutes(bookingRules.maxDurationMinutes)}.`,
  },
  START_TIME_IN_PAST: {
    title: 'Time has passed',
    message: 'That time has already started. Choose a later one.',
  },
  OUTSIDE_OPENING_HOURS: {
    title: 'Outside opening hours',
    message: 'The reservation must lie within the room’s opening hours on a single day.',
  },
  DUPLICATE_ROOM_CODE: {
    title: 'Room code in use',
    message: 'Another room already has this code. Choose a different one; nothing was saved.',
  },
  DUPLICATE_SEAT_LABEL: {
    title: 'Seat label in use',
    message: 'Another seat of this room, retired seats included, already has this label. Nothing was saved.',
  },
  ROOM_HAS_ACTIVE_RESERVATIONS: {
    title: 'The room still has reservations',
    message:
      'Some of its seats have confirmed or checked-in reservations that haven’t ended, so it can’t be deactivated. Nothing was changed, and no reservation was cancelled: cancel them first, or deactivate the room once they have ended.',
  },
  SEAT_HAS_ACTIVE_RESERVATIONS: {
    title: 'The seat still has reservations',
    message:
      'It has a confirmed or checked-in reservation that hasn’t ended, so it can’t be retired. Nothing was changed, and no reservation was cancelled: cancel it first, or retire the seat once it has ended.',
  },
  MALFORMED_REQUEST: {
    title: 'Request refused',
    message: 'The server couldn’t read the request, and nothing was changed.',
  },
};

/** Codes whose server detail names exact times or counts the generic message can't. */
const DETAILED: Readonly<Record<string, string>> = {
  BEYOND_BOOKING_HORIZON: 'Too far ahead',
  CHECK_IN_TOO_EARLY: 'Check-in isn’t open yet',
  CHECK_IN_TOO_LATE: 'Check-in has closed',
  OPENING_HOURS_CONFLICT: 'The new hours leave out reservations',
};

/** Wording for a page's own context, by code, used instead of the general message. */
export type ErrorOverrides = Readonly<Partial<Record<string, ErrorDescription>>>;

export function describeError(error: unknown, overrides: ErrorOverrides = {}): ErrorDescription {
  if (!isApiError(error)) {
    return { title: 'Something went wrong', message: 'An unexpected error occurred. Try again.' };
  }
  const detailedTitle = DETAILED[error.code];
  if (detailedTitle !== undefined && error.detail !== null) {
    return { title: detailedTitle, message: error.detail };
  }
  const known = overrides[error.code] ?? MESSAGES[error.code];
  if (known !== undefined) {
    if (error.retryAfterSeconds !== null && error.status === 503) {
      return { ...known, message: `${known.message} (about ${String(error.retryAfterSeconds)} s)` };
    }
    return known;
  }
  if (error.status >= 500) {
    return { title: 'Server error', message: 'The server couldn’t complete the request. Try again later.' };
  }
  if (error.status === 400 && error.fieldErrors.length > 0) {
    return { title: 'Check the form', message: 'Some fields need attention.' };
  }
  return {
    title: 'Request failed',
    message: error.detail ?? 'The request couldn’t be completed.',
  };
}
