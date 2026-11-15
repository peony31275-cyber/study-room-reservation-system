import { useEffect, useState } from 'react';
import type { Temporal } from 'temporal-polyfill';
import { now } from '../time/libraryTime';

/**
 * The current instant, refreshed every `intervalMs`: often enough for "is check-in open yet?" to change on
 * screen without a reload. The server still decides when the student acts.
 */
export function useNow(intervalMs = 15_000): Temporal.Instant {
  const [current, setCurrent] = useState(now);
  useEffect(() => {
    const timer = window.setInterval(() => {
      setCurrent(now());
    }, intervalMs);
    return () => {
      window.clearInterval(timer);
    };
  }, [intervalMs]);
  return current;
}
