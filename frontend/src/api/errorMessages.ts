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
    message: 'Check your connection and try again. Nothing was changed.',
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
};

/** Codes whose server detail names exact times the generic message can't. */
const DETAILED = new Set(['BEYOND_BOOKING_HORIZON', 'CHECK_IN_TOO_EARLY', 'CHECK_IN_TOO_LATE']);

export function describeError(error: unknown): ErrorDescription {
  if (!isApiError(error)) {
    return { title: 'Something went wrong', message: 'An unexpected error occurred. Try again.' };
  }
  if (DETAILED.has(error.code) && error.detail !== null) {
    const title =
      error.code === 'BEYOND_BOOKING_HORIZON'
        ? 'Too far ahead'
        : error.code === 'CHECK_IN_TOO_EARLY'
          ? 'Check-in isn’t open yet'
          : 'Check-in has closed';
    return { title, message: error.detail };
  }
  const known = MESSAGES[error.code];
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
