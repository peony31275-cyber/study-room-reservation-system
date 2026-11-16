import { useEffect, useRef } from 'react';
import { useBlocker, type Blocker } from 'react-router';

/**
 * While a form has unsaved changes, leaving it asks first: a navigation within the app is held back
 * (useBlocker; the page shows a confirmation and calls blocker.proceed() or blocker.reset()), and closing or
 * reloading the tab gets the browser's own warning. `allowLeaving()` lets the next navigation through
 * without asking, as after a successful save.
 */
export function useUnsavedChanges(dirty: boolean): {
  readonly blocker: Blocker;
  readonly allowLeaving: () => void;
} {
  const allowed = useRef(false);
  const blocker = useBlocker(
    ({ currentLocation, nextLocation }) =>
      dirty && !allowed.current && currentLocation.pathname !== nextLocation.pathname,
  );

  useEffect(() => {
    if (!dirty) {
      return undefined;
    }
    const listener = (event: BeforeUnloadEvent) => {
      event.preventDefault();
    };
    window.addEventListener('beforeunload', listener);
    return () => {
      window.removeEventListener('beforeunload', listener);
    };
  }, [dirty]);

  return {
    blocker,
    allowLeaving: () => {
      allowed.current = true;
    },
  };
}
