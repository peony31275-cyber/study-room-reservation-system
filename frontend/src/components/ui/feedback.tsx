import type { ReactNode } from 'react';
import { describeError } from '../../api/errorMessages';
import { Button } from './Button';
import styles from './feedback.module.css';
import { Icon, type IconName } from './Icon';
import { Spinner } from './Spinner';

export type AlertTone = 'info' | 'success' | 'warning' | 'danger';

const ALERT_ICONS: Record<AlertTone, IconName> = {
  info: 'info',
  success: 'checkCircle',
  warning: 'alert',
  danger: 'alert',
};

interface AlertProps {
  readonly tone?: AlertTone;
  readonly title?: string;
  readonly children?: ReactNode;
  readonly action?: ReactNode;
}

/** A message in a coloured box. Errors and warnings are announced at once (role alert), the rest politely. */
export function Alert({ tone = 'info', title, children, action }: AlertProps) {
  return (
    <div
      className={`${styles.alert} ${styles[tone] ?? ''}`}
      role={tone === 'danger' || tone === 'warning' ? 'alert' : 'status'}
    >
      <Icon name={ALERT_ICONS[tone]} className={styles.alertIcon} />
      <div className={styles.alertBody}>
        {title !== undefined && <p className={styles.alertTitle}>{title}</p>}
        {children !== undefined && <div className={styles.alertText}>{children}</div>}
      </div>
      {action !== undefined && <div className={styles.alertAction}>{action}</div>}
    </div>
  );
}

/** Something is loading: a spinner, and the same in words for screen readers. */
export function LoadingState({ label = 'Loading…' }: { readonly label?: string }) {
  return (
    <div className={styles.loading} role="status" aria-live="polite">
      <Spinner size={24} />
      <span>{label}</span>
    </div>
  );
}

interface EmptyStateProps {
  readonly icon?: IconName;
  readonly title: string;
  readonly children?: ReactNode;
  readonly action?: ReactNode;
}

export function EmptyState({ icon = 'search', title, children, action }: EmptyStateProps) {
  return (
    <div className={styles.empty}>
      <span className={styles.emptyIcon}>
        <Icon name={icon} size={28} />
      </span>
      <p className={styles.emptyTitle}>{title}</p>
      {children !== undefined && <div className={styles.emptyText}>{children}</div>}
      {action !== undefined && <div className={styles.emptyAction}>{action}</div>}
    </div>
  );
}

interface ErrorStateProps {
  readonly error: unknown;
  readonly onRetry?: () => void;
  readonly retrying?: boolean;
}

/** A failed load: what went wrong, in the user's terms, and a way to try again. */
export function ErrorState({ error, onRetry, retrying = false }: ErrorStateProps) {
  const { title, message } = describeError(error);
  return (
    <Alert
      tone="danger"
      title={title}
      action={
        onRetry === undefined ? undefined : (
          <Button variant="secondary" size="sm" onClick={onRetry} loading={retrying}>
            Try again
          </Button>
        )
      }
    >
      {message}
    </Alert>
  );
}
