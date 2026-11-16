import { useRef, useState } from 'react';
import { Link } from 'react-router';
import type { AdminRoomDetails } from '../../api/admin';
import { isApiError } from '../../api/ApiError';
import { useChangeRoomStatus } from '../../api/adminQueries';
import { describeError, type ErrorDescription, type ErrorOverrides } from '../../api/errorMessages';
import { Button } from '../../components/ui/Button';
import { ConfirmDialog } from '../../components/ui/ConfirmDialog';
import { Alert } from '../../components/ui/feedback';
import { Badge, Card, CardHeader } from '../../components/ui/layout';
import { useNotify } from '../../components/ui/notify';
import styles from '../../pages/admin/Admin.module.css';
import { blockingReservationsPath } from './adminLinks';

const STATUS_ERRORS: ErrorOverrides = {
  OPTIMISTIC_LOCK_CONFLICT: {
    title: 'The room changed in the meantime',
    message:
      'Someone else changed this room after the page loaded it, so nothing was changed. The page now shows its latest version: check it, then try again.',
  },
};

/**
 * PATCH /api/v1/admin/rooms/{id}/status, with the version on screen. Deactivating asks first, and the server
 * refuses it while any seat has a confirmed or checked-in reservation that hasn't ended: reservations are
 * never cancelled automatically, and the page never says they were.
 */
export function RoomStatusCard({ room }: { readonly room: AdminRoomDetails }) {
  const change = useChangeRoomStatus(room.id);
  const notify = useNotify();
  const [confirming, setConfirming] = useState(false);
  const [failure, setFailure] = useState<{ code: string; description: ErrorDescription } | null>(null);
  const submitting = useRef(false);

  const run = (active: boolean) => {
    if (submitting.current) {
      return;
    }
    submitting.current = true;
    setFailure(null);
    change.mutate(
      { active, version: room.version },
      {
        onSuccess: (saved) => {
          setConfirming(false);
          notify(
            active
              ? {
                  title: 'Room activated',
                  message: `${saved.code} is open to students (version ${String(saved.version)}).`,
                }
              : {
                  title: 'Room deactivated',
                  message: `${saved.code} is hidden from students (version ${String(saved.version)}). Nothing was deleted.`,
                },
          );
        },
        onError: (error) => {
          setConfirming(false);
          setFailure({
            code: isApiError(error) ? error.code : '',
            description: describeError(error, STATUS_ERRORS),
          });
        },
        onSettled: () => {
          submitting.current = false;
        },
      },
    );
  };

  return (
    <Card as="section" aria-labelledby="status-heading">
      <CardHeader titleId="status-heading" title="Status" />
      <div className={styles.stack}>
        <p>
          <Badge tone={room.active ? 'green' : 'amber'}>{room.active ? 'Active' : 'Inactive'}</Badge>
        </p>
        <p className={styles.statDetail}>
          {room.active
            ? 'Students can see the room and book its seats in service.'
            : 'Students can’t see the room or its seats. Each seat keeps its own status, so activating the room brings it back as it was.'}
        </p>
        {!room.active && room.activeSeats === 0 && (
          <Alert tone="info">
            It has no seats in service: once active, students would see it but couldn’t book.
          </Alert>
        )}
        {failure !== null && (
          <Alert tone="danger" title={failure.description.title}>
            {failure.description.message}
            {failure.code === 'ROOM_HAS_ACTIVE_RESERVATIONS' && (
              <>
                {' '}
                <Link to={blockingReservationsPath({ roomId: room.id })}>
                  See the reservations that block it
                </Link>
              </>
            )}
          </Alert>
        )}
        <div>
          {room.active ? (
            <Button
              variant="secondary"
              disabled={change.isPending}
              onClick={() => {
                setFailure(null);
                setConfirming(true);
              }}
            >
              Deactivate room
            </Button>
          ) : (
            <Button
              variant="accent"
              loading={change.isPending}
              onClick={() => {
                run(true);
              }}
            >
              Activate room
            </Button>
          )}
        </div>
      </div>
      <ConfirmDialog
        open={confirming}
        title={`Deactivate ${room.code}?`}
        confirmLabel="Deactivate room"
        cancelLabel="Keep it active"
        tone="danger"
        pending={change.isPending}
        onConfirm={() => {
          run(false);
        }}
        onCancel={() => {
          setConfirming(false);
        }}
      >
        <p>
          Students will no longer see {room.name} or its seats, and can’t book them. Nothing is deleted, and
          it can be activated again.
        </p>
        <p style={{ marginTop: 'var(--space-3)' }}>
          If a seat has a confirmed or checked-in reservation that hasn’t ended, the server refuses:
          reservations are never cancelled automatically.
        </p>
      </ConfirmDialog>
    </Card>
  );
}
