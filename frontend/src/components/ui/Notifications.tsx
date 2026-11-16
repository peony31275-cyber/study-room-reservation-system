import { useCallback, useEffect, useRef, useState, type ReactNode } from 'react';
import { Icon } from './Icon';
import { NotificationsContext, type NotificationInput } from './notify';
import styles from './Notifications.module.css';

interface Shown extends NotificationInput {
  readonly id: number;
}

const VISIBLE_FOR_MS = 5000;

/**
 * Success messages in a corner of the screen, in a polite live region that's always present. They never
 * take a click from the page under them: only their close button is clickable.
 */
export function NotificationsProvider({ children }: { readonly children: ReactNode }) {
  const [shown, setShown] = useState<readonly Shown[]>([]);
  const nextId = useRef(1);
  const timers = useRef(new Map<number, number>());

  const dismiss = useCallback((id: number) => {
    const timer = timers.current.get(id);
    if (timer !== undefined) {
      window.clearTimeout(timer);
      timers.current.delete(id);
    }
    setShown((items) => items.filter((item) => item.id !== id));
  }, []);

  const notify = useCallback(
    (notification: NotificationInput) => {
      const id = nextId.current++;
      // At most two at once: the newest, and the one before it.
      setShown((items) => [...items.slice(-1), { ...notification, id }]);
      timers.current.set(
        id,
        window.setTimeout(() => {
          dismiss(id);
        }, VISIBLE_FOR_MS),
      );
    },
    [dismiss],
  );

  useEffect(() => {
    const pending = timers.current;
    return () => {
      for (const timer of pending.values()) {
        window.clearTimeout(timer);
      }
    };
  }, []);

  return (
    <NotificationsContext.Provider value={notify}>
      {children}
      <div
        className={styles.region}
        aria-live="polite"
        aria-atomic="false"
        aria-label="Notifications"
        role="log"
      >
        {shown.map((item) => (
          <div key={item.id} className={styles.toast}>
            <Icon name="checkCircle" className={styles.icon} />
            <div className={styles.text}>
              <p className={styles.title}>{item.title}</p>
              {item.message !== undefined && <p className={styles.message}>{item.message}</p>}
            </div>
            <button
              type="button"
              className={styles.close}
              onClick={() => {
                dismiss(item.id);
              }}
            >
              <Icon name="x" size={16} />
              <span className="visually-hidden">Dismiss notification</span>
            </button>
          </div>
        ))}
      </div>
    </NotificationsContext.Provider>
  );
}
