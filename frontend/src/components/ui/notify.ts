import { createContext, useContext } from 'react';

export interface NotificationInput {
  readonly title: string;
  readonly message?: string;
}

export const NotificationsContext = createContext<((notification: NotificationInput) => void) | null>(null);

/**
 * Shows a short success message for an action that succeeded: announced politely to screen readers, gone
 * by itself after a few seconds or when dismissed. Failures are never toasts: they stay on the page, next
 * to what failed, until the next attempt.
 */
export function useNotify(): (notification: NotificationInput) => void {
  const notify = useContext(NotificationsContext);
  if (notify === null) {
    throw new Error('useNotify must be used inside <NotificationsProvider>');
  }
  return notify;
}
