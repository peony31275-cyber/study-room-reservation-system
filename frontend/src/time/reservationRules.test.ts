import { Temporal } from 'temporal-polyfill';
import { describe, expect, it } from 'vitest';
import { canCancel, cancellationDeadline, checkInState } from './reservationRules';

const start = Temporal.Instant.from('2026-11-20T18:00:00Z');
const end = Temporal.Instant.from('2026-11-20T20:00:00Z');
const confirmed = { status: 'CONFIRMED' as const, start, end };
const minutes = (count: number) => start.add({ minutes: count });

describe('cancellation', () => {
  it('closes 15 minutes before the start, that instant excluded', () => {
    expect(cancellationDeadline(start).toString()).toBe('2026-11-20T17:45:00Z');
    expect(canCancel(confirmed, minutes(-16))).toBe(true);
    expect(canCancel(confirmed, minutes(-15))).toBe(false);
  });

  it('applies only to a confirmed reservation', () => {
    expect(canCancel({ ...confirmed, status: 'CHECKED_IN' }, minutes(-60))).toBe(false);
    expect(canCancel({ ...confirmed, status: 'CANCELLED' }, minutes(-60))).toBe(false);
  });
});

describe('check-in', () => {
  it('opens 15 minutes before the start and closes 15 minutes after it, both instants included', () => {
    expect(checkInState(confirmed, minutes(-16))).toBe('not-yet');
    expect(checkInState(confirmed, minutes(-15))).toBe('open');
    expect(checkInState(confirmed, minutes(15))).toBe('open');
    expect(checkInState(confirmed, minutes(15).add({ seconds: 1 }))).toBe('closed');
  });

  it('is never open once the reservation has ended', () => {
    const short = { status: 'CONFIRMED' as const, start, end: minutes(10) };
    expect(checkInState(short, minutes(10))).toBe('closed');
  });

  it('applies only to a confirmed reservation', () => {
    expect(checkInState({ ...confirmed, status: 'CHECKED_IN' }, start)).toBe('not-applicable');
    expect(checkInState({ ...confirmed, status: 'NO_SHOW' }, start)).toBe('not-applicable');
  });
});
