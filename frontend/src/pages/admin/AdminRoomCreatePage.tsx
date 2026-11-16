import { useRef, useState, type SubmitEvent } from 'react';
import { useNavigate } from 'react-router';
import { isApiError } from '../../api/ApiError';
import { useCreateRoom } from '../../api/adminQueries';
import { describeError, type ErrorDescription } from '../../api/errorMessages';
import { Breadcrumbs } from '../../components/ui/Breadcrumbs';
import { Button, ButtonLink } from '../../components/ui/Button';
import { Alert } from '../../components/ui/feedback';
import { Card, CardHeader, PageHeader } from '../../components/ui/layout';
import { useNotify } from '../../components/ui/notify';
import { LeaveDialog } from '../../features/admin/LeaveDialog';
import { RoomFormFields } from '../../features/admin/RoomFormFields';
import {
  createRequestOf,
  EMPTY_ROOM_FORM,
  hasRoomErrors,
  roomFormProblem,
  serverRoomErrors,
  validateRoomForm,
  type RoomFormErrors,
} from '../../features/admin/roomForm';
import { useDocumentTitle } from '../../hooks/useDocumentTitle';
import { useRevealWhen } from '../../hooks/useRevealWhen';
import { useUnsavedChanges } from '../../hooks/useUnsavedChanges';
import styles from './Admin.module.css';

/**
 * POST /api/v1/admin/rooms. The new room gets version 0 and no seats; its page, where seats are added,
 * opens once it's created. One request per submission, however fast the button is pressed.
 */
export function AdminRoomCreatePage() {
  useDocumentTitle('New room · Administration');
  const navigate = useNavigate();
  const notify = useNotify();
  const create = useCreateRoom();
  const [values, setValues] = useState(EMPTY_ROOM_FORM);
  const [errors, setErrors] = useState<RoomFormErrors>({});
  const [failure, setFailure] = useState<ErrorDescription | null>(null);
  const [otherErrors, setOtherErrors] = useState<readonly string[]>([]);
  const submitting = useRef(false);
  const failureRef = useRef<HTMLDivElement>(null);
  useRevealWhen(failureRef, failure);
  const dirty = JSON.stringify(values) !== JSON.stringify(EMPTY_ROOM_FORM);
  const { blocker, allowLeaving } = useUnsavedChanges(dirty);

  const submit = () => {
    if (submitting.current) {
      return;
    }
    const found = validateRoomForm(values);
    setErrors(found);
    setOtherErrors([]);
    if (hasRoomErrors(found)) {
      setFailure(roomFormProblem(found));
      return;
    }
    setFailure(null);
    submitting.current = true;
    create.mutate(createRequestOf(values), {
      onSuccess: (room) => {
        allowLeaving();
        notify({
          title: 'Room created',
          message: room.active
            ? `${room.code} is open to students. Add its seats next.`
            : `${room.code} is inactive: add its seats, then activate it.`,
        });
        void navigate(`/admin/rooms/${String(room.id)}`);
      },
      onError: (error) => {
        if (isApiError(error) && error.code === 'DUPLICATE_ROOM_CODE') {
          setErrors({ code: 'Another room already has this code.' });
        } else if (isApiError(error) && error.fieldErrors.length > 0) {
          const mapped = serverRoomErrors(error.fieldErrors);
          setErrors(mapped.errors);
          setOtherErrors(mapped.other);
        }
        setFailure(describeError(error));
      },
      onSettled: () => {
        submitting.current = false;
      },
    });
  };

  return (
    <>
      <PageHeader
        eyebrow={
          <Breadcrumbs
            items={[
              { label: 'Administration', to: '/admin' },
              { label: 'Rooms', to: '/admin/rooms' },
              { label: 'New room' },
            ]}
          />
        }
        title="New room"
        description="It starts with version 0 and no seats: you add its seats on its page, once it’s created."
      />
      <Card as="section" aria-labelledby="room-form-heading">
        <CardHeader titleId="room-form-heading" title="Room details" />
        <form
          noValidate
          onSubmit={(event: SubmitEvent<HTMLFormElement>) => {
            event.preventDefault();
            submit();
          }}
        >
          {failure !== null && (
            <div ref={failureRef} tabIndex={-1} style={{ marginBottom: 'var(--space-4)' }}>
              <Alert tone="danger" title={failure.title}>
                {failure.message}
                {otherErrors.length > 0 && (
                  <ul className={styles.problemList}>
                    {otherErrors.map((item) => (
                      <li key={item}>{item}</li>
                    ))}
                  </ul>
                )}
              </Alert>
            </div>
          )}
          <RoomFormFields
            mode="create"
            values={values}
            errors={errors}
            disabled={create.isPending}
            onChange={setValues}
          />
          <div className={styles.formActions}>
            <ButtonLink to="/admin/rooms" variant="secondary">
              Cancel
            </ButtonLink>
            <Button type="submit" variant="primary" loading={create.isPending}>
              Create room
            </Button>
          </div>
        </form>
      </Card>
      <LeaveDialog blocker={blocker}>
        The new room hasn’t been created. If you leave, what you entered is lost.
      </LeaveDialog>
    </>
  );
}
