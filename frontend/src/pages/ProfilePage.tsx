import { useQuery } from '@tanstack/react-query';
import { useNavigate } from 'react-router';
import { Temporal } from 'temporal-polyfill';
import { getMe } from '../api/auth';
import { useAuth } from '../auth/authContext';
import { Button } from '../components/ui/Button';
import { ErrorState, LoadingState } from '../components/ui/feedback';
import { Icon } from '../components/ui/Icon';
import { Card, CardHeader, PageHeader } from '../components/ui/layout';
import { bookingRules } from '../config';
import { useDocumentTitle } from '../hooks/useDocumentTitle';
import { formatDateTime } from '../time/format';
import styles from './Page.module.css';

const ROLE_LABELS = { STUDENT: 'Student', ADMIN: 'Administrator' } as const;

/** The account, read again from GET /api/v1/users/me (the server's current data), and the session. */
export function ProfilePage() {
  useDocumentTitle('Profile');
  const { session, signOut } = useAuth();
  const navigate = useNavigate();
  const me = useQuery({ queryKey: ['me'], queryFn: () => getMe() });

  const expires =
    session === null
      ? null
      : formatDateTime(
          Temporal.Instant.fromEpochMilliseconds(session.expiresAt).toZonedDateTimeISO(bookingRules.timeZone),
        );

  return (
    <>
      <PageHeader title="Profile" description="Your account and your session on this device." />
      <div className={styles.withSidebar}>
        <Card as="section" aria-labelledby="account-heading">
          <CardHeader titleId="account-heading" title="Account" />
          {me.isPending && <LoadingState label="Loading your account…" />}
          {me.isError && (
            <ErrorState error={me.error} onRetry={() => void me.refetch()} retrying={me.isFetching} />
          )}
          {me.isSuccess && (
            <dl className={styles.details}>
              <dt>Name</dt>
              <dd>{me.data.fullName}</dd>
              <dt>Email</dt>
              <dd>{me.data.email}</dd>
              <dt>Account type</dt>
              <dd>{ROLE_LABELS[me.data.role]}</dd>
            </dl>
          )}
        </Card>
        <Card as="section" aria-labelledby="session-heading">
          <CardHeader titleId="session-heading" title="Session" />
          <div className={styles.stack} style={{ gap: 'var(--space-4)' }}>
            {expires !== null && <p>Signed in until {expires}.</p>}
            <p className={styles.muted}>
              Your session is kept in this tab’s memory only, never stored on the device: reloading or closing
              the tab signs you out.
            </p>
            <Button
              variant="secondary"
              icon={<Icon name="logout" size={18} />}
              onClick={() => {
                signOut();
                void navigate('/login', { replace: true });
              }}
            >
              Sign out
            </Button>
          </div>
        </Card>
      </div>
    </>
  );
}
