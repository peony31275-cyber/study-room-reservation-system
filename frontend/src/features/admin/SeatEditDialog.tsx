import { useRef, useState } from 'react';
import type { AdminRoomDetails, AdminSeat, UpdateSeatRequest } from '../../api/admin';
import { isApiError } from '../../api/ApiError';
import { useUpdateSeat } from '../../api/adminQueries';
import { describeError, type ErrorDescription } from '../../api/errorMessages';
import { Button } from '../../components/ui/Button';
import { Dialog } from '../../components/ui/Dialog';
import { Alert } from '../../components/ui/feedback';
import { Checkbox, FieldGroup, TextField } from '../../components/ui/form';
import { Icon } from '../../components/ui/Icon';
import { useNotify } from '../../components/ui/notify';
import styles from '../../pages/admin/Admin.module.css';
import { LABEL_MAX_LENGTH, labelProblem, normalizeLabel } from './seatLabels';

const LABEL_TAKEN = 'Another seat of this room already has this label (retired seats included).';

interface SeatEditDialogProps {
  readonly room: AdminRoomDetails;
  /** The seat as the latest read of the room has it. */
  readonly seat: AdminSeat;
  readonly onClose: () => void;
}

/**
 * PATCH /api/v1/admin/seats/{id}: the label and features, with the version the dialog opened at; only what
 * changed is sent. Retiring and reinstating are separate actions in the seat table. A seat never moves to
 * another room. A stale version is refused by the server and never overwritten.
 */
export function SeatEditDialog({ room, seat: latest, onClose }: SeatEditDialogProps) {
  const update = useUpdateSeat(room.id);
  const notify = useNotify();
  const [base, setBase] = useState(latest);
  const [label, setLabel] = useState(latest.label);
  const [power, setPower] = useState(latest.hasPowerOutlet);
  const [nearWindow, setNearWindow] = useState(latest.nearWindow);
  const [labelError, setLabelError] = useState<string | undefined>(undefined);
  const [failure, setFailure] = useState<ErrorDescription | null>(null);
  const [conflict, setConflict] = useState(false);
  const submitting = useRef(false);
  const newer = latest.version > base.version ? latest : null;

  const submit = () => {
    if (submitting.current || conflict) {
      return;
    }
    const normalized = normalizeLabel(label);
    const problem =
      labelProblem(label) ??
      (room.seats.some((other) => other.id !== base.id && other.label === normalized) ? LABEL_TAKEN : null);
    setLabelError(problem ?? undefined);
    setFailure(null);
    if (problem !== null) {
      return;
    }
    const request: UpdateSeatRequest = {
      ...(normalized === base.label ? {} : { label: normalized }),
      ...(power === base.hasPowerOutlet ? {} : { hasPowerOutlet: power }),
      ...(nearWindow === base.nearWindow ? {} : { nearWindow }),
      version: base.version,
    };
    if (Object.keys(request).length === 1) {
      onClose();
      return;
    }
    submitting.current = true;
    update.mutate(
      { seatId: base.id, request },
      {
        onSuccess: (saved) => {
          notify({
            title: `Seat ${saved.label} saved`,
            message: `It’s now at version ${String(saved.version)}.`,
          });
          onClose();
        },
        onError: (error) => {
          if (isApiError(error) && error.code === 'OPTIMISTIC_LOCK_CONFLICT') {
            setConflict(true);
            return;
          }
          if (isApiError(error) && error.code === 'DUPLICATE_SEAT_LABEL') {
            setLabelError(LABEL_TAKEN);
          } else if (isApiError(error) && error.fieldError('label') !== undefined) {
            setLabelError(error.fieldError('label'));
          }
          setFailure(describeError(error));
        },
        onSettled: () => {
          submitting.current = false;
        },
      },
    );
  };

  const loadLatest = () => {
    setBase(latest);
    setLabel(latest.label);
    setPower(latest.hasPowerOutlet);
    setNearWindow(latest.nearWindow);
    setConflict(false);
    setFailure(null);
    setLabelError(undefined);
  };

  return (
    <Dialog
      open
      title={`Edit seat ${base.label}`}
      onClose={onClose}
      closable={!update.isPending}
      onSubmit={submit}
      describe={false}
      footer={
        <>
          <Button variant="secondary" onClick={onClose} disabled={update.isPending}>
            Cancel
          </Button>
          <Button type="submit" variant="primary" loading={update.isPending} disabled={conflict}>
            Save seat
          </Button>
        </>
      }
    >
      <div className={styles.stack}>
        <TextField
          label="Label"
          required
          value={label}
          autoComplete="off"
          spellCheck={false}
          maxLength={LABEL_MAX_LENGTH + 10}
          hint="Unique in the room, retired seats included. Letters and digits, with single hyphens between them; stored upper-case."
          error={labelError}
          onChange={(event) => {
            setLabel(event.target.value);
          }}
        />
        <FieldGroup legend="Features">
          <div className={styles.checkRow}>
            <Checkbox
              label="Power outlet"
              checked={power}
              onChange={(event) => {
                setPower(event.target.checked);
              }}
            />
            <Checkbox
              label="By a window"
              checked={nearWindow}
              onChange={(event) => {
                setNearWindow(event.target.checked);
              }}
            />
          </div>
        </FieldGroup>
        <p className={styles.hintText}>
          Version {base.version}. A seat stays in its room for life: to move one, retire it and add a new seat
          there.
        </p>
        {conflict && (
          <Alert
            tone="warning"
            title="This seat changed in the meantime"
            action={
              <Button
                variant="secondary"
                size="sm"
                icon={<Icon name="refresh" size={16} />}
                disabled={newer === null}
                onClick={loadLatest}
              >
                Load the latest version
              </Button>
            }
          >
            Someone saved a newer version of seat {base.label}, so your change wasn’t saved.
            {newer === null
              ? ' Reading the latest version…'
              : ` It’s now at version ${String(newer.version)}.`}
          </Alert>
        )}
        {failure !== null && (
          <Alert tone="danger" title={failure.title}>
            {failure.message}
          </Alert>
        )}
      </div>
    </Dialog>
  );
}
