import { useRef, useState } from 'react';
import type { AdminReservation } from '../../api/admin';
import { isApiError } from '../../api/ApiError';
import { useCancelReservationAsAdmin } from '../../api/adminQueries';
import { describeError, type ErrorDescription, type ErrorOverrides } from '../../api/errorMessages';
import { Button } from '../../components/ui/Button';
import { Dialog } from '../../components/ui/Dialog';
import { Alert } from '../../components/ui/feedback';
import { TextField } from '../../components/ui/form';
import { useNotify } from '../../components/ui/notify';
import styles from '../../pages/admin/Admin.module.css';
import { formatInterval } from '../../time/format';
import { fromApiInstant } from '../../time/libraryTime';
import { REASON_MAX_LENGTH, reasonProblem } from './reservationNotes';

const CANCEL_ERRORS: ErrorOverrides = {
  RESERVATION_NOT_CANCELLABLE: {
    title: 'Can’t be cancelled',
    message:
      'It isn’t confirmed any more, or it has ended, so nothing was cancelled. The list now shows its current status.',
  },
  OPTIMISTIC_LOCK_CONFLICT: {
    title: 'Changed in the meantime',
    message:
      'It changed at the same moment (a check-in, say), so nothing was cancelled. The list now shows its current state.',
  },
};

/**
 * DELETE /api/v1/admin/reservations/{id}, with an optional reason (a query parameter, as the backend takes
 * it). The reservation stays as history, CANCELLED, with the administrator recorded; its owner sees that
 * the library cancelled it, and why.
 */
export function CancelReservationDialog({
  reservation,
  onClose,
}: {
  readonly reservation: AdminReservation;
  readonly onClose: () => void;
}) {
  const cancel = useCancelReservationAsAdmin();
  const notify = useNotify();
  const [reason, setReason] = useState('');
  const [reasonError, setReasonError] = useState<string | undefined>(undefined);
  const [failure, setFailure] = useState<ErrorDescription | null>(null);
  const submitting = useRef(false);

  const submit = () => {
    if (submitting.current) {
      return;
    }
    const problem = reasonProblem(reason);
    setReasonError(problem);
    setFailure(null);
    if (problem !== undefined) {
      return;
    }
    const trimmed = reason.trim();
    submitting.current = true;
    cancel.mutate(
      { id: reservation.id, reason: trimmed === '' ? undefined : trimmed },
      {
        onSuccess: (saved) => {
          notify({
            title: `Reservation #${String(saved.id)} cancelled`,
            message: `Seat ${saved.seat.label} in ${saved.room.code} is free again for that time.`,
          });
          onClose();
        },
        onError: (error) => {
          const fieldMessage = isApiError(error) ? error.fieldError('reason') : undefined;
          if (fieldMessage !== undefined) {
            setReasonError(fieldMessage);
          }
          setFailure(describeError(error, CANCEL_ERRORS));
        },
        onSettled: () => {
          submitting.current = false;
        },
      },
    );
  };

  const start = fromApiInstant(reservation.startTime);
  const end = fromApiInstant(reservation.endTime);
  const owner = reservation.owner.fullName ?? `account #${String(reservation.owner.id)}`;
  return (
    <Dialog
      open
      title={`Cancel reservation #${String(reservation.id)}?`}
      onClose={onClose}
      closable={!cancel.isPending}
      onSubmit={submit}
      describe={false}
      footer={
        <>
          <Button variant="secondary" onClick={onClose} disabled={cancel.isPending}>
            Keep it
          </Button>
          <Button type="submit" variant="danger" loading={cancel.isPending}>
            Cancel reservation
          </Button>
        </>
      }
    >
      <div className={styles.stack}>
        <p>
          {owner}’s reservation of seat {reservation.seat.label} in {reservation.room.name} (
          {reservation.room.code}), {formatInterval(start, end)}.
        </p>
        <p className={styles.hintText}>
          It becomes cancelled, with you recorded as the one who cancelled it, and the seat is free again at
          once. Nothing is deleted. The student sees that the library cancelled it, and your reason if you
          give one.
        </p>
        <TextField
          label="Reason for the student"
          value={reason}
          autoComplete="off"
          hint={`Optional. One line, at most ${String(REASON_MAX_LENGTH)} characters (${String(reason.trim().length)} now).`}
          error={reasonError}
          onChange={(event) => {
            setReason(event.target.value);
          }}
        />
        {failure !== null && (
          <Alert tone="danger" title={failure.title}>
            {failure.message}
          </Alert>
        )}
      </div>
    </Dialog>
  );
}
