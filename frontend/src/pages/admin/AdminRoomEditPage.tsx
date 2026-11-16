import { useRef, useState, type SubmitEvent } from 'react';
import { useNavigate, useParams } from 'react-router';
import type { AdminRoomDetails } from '../../api/admin';
import { isApiError } from '../../api/ApiError';
import { useAdminRoomQuery, useUpdateRoom } from '../../api/adminQueries';
import { describeError, type ErrorDescription } from '../../api/errorMessages';
import { Breadcrumbs } from '../../components/ui/Breadcrumbs';
import { Button, ButtonLink } from '../../components/ui/Button';
import { Alert, ErrorState, LoadingState } from '../../components/ui/feedback';
import { Icon } from '../../components/ui/Icon';
import { Card, CardHeader, PageHeader } from '../../components/ui/layout';
import { useNotify } from '../../components/ui/notify';
import { LeaveDialog } from '../../features/admin/LeaveDialog';
import { RoomFormFields } from '../../features/admin/RoomFormFields';
import {
  changedRoomFields,
  hasRoomErrors,
  ROOM_FIELD_LABELS,
  roomFormProblem,
  roomFormValues,
  serverRoomErrors,
  updateRequestOf,
  validateRoomForm,
  type RoomFormErrors,
} from '../../features/admin/roomForm';
import { idFromParam } from '../../features/admin/routeIds';
import { useDocumentTitle } from '../../hooks/useDocumentTitle';
import { useRevealWhen } from '../../hooks/useRevealWhen';
import { useUnsavedChanges } from '../../hooks/useUnsavedChanges';
import styles from './Admin.module.css';
import { AdminRoomNotFound } from './AdminRoomNotFound';

/** PATCH /api/v1/admin/rooms/{id}: a room's details, never its status (that's on the room's page). */
export function AdminRoomEditPage() {
  const id = idFromParam(useParams().roomId);
  if (id === null) {
    return <AdminRoomNotFound />;
  }
  return <EditLoader key={id} id={id} />;
}

function EditLoader({ id }: { readonly id: number }) {
  const room = useAdminRoomQuery(id);
  useDocumentTitle(
    room.data === undefined ? 'Edit room · Administration' : `Edit ${room.data.code} · Administration`,
  );
  if (room.isError && isApiError(room.error) && room.error.status === 404) {
    return <AdminRoomNotFound />;
  }
  if (room.isError) {
    return (
      <>
        <PageHeader title="Edit room" />
        <ErrorState error={room.error} onRetry={() => void room.refetch()} retrying={room.isFetching} />
      </>
    );
  }
  if (room.isPending) {
    return <LoadingState label="Loading the room…" />;
  }
  return <RoomEditor latest={room.data} />;
}

/**
 * The form is filled once, from the version it's based on, and isn't touched by later reads of the room.
 * Saving sends only the fields changed, with that version. If someone else saved in between, the server
 * refuses (409 OPTIMISTIC_LOCK_CONFLICT) and nothing is overwritten: the page says what changed, and the
 * latest version replaces the form only when asked to.
 */
function RoomEditor({ latest }: { readonly latest: AdminRoomDetails }) {
  const navigate = useNavigate();
  const notify = useNotify();
  const [base, setBase] = useState(latest);
  const save = useUpdateRoom(base.id);
  const [values, setValues] = useState(() => roomFormValues(latest));
  const [errors, setErrors] = useState<RoomFormErrors>({});
  const [failure, setFailure] = useState<ErrorDescription | null>(null);
  const [otherErrors, setOtherErrors] = useState<readonly string[]>([]);
  const [conflict, setConflict] = useState(false);
  const [nothingToSave, setNothingToSave] = useState(false);
  const submitting = useRef(false);
  const failureRef = useRef<HTMLDivElement>(null);
  const conflictRef = useRef<HTMLDivElement>(null);
  useRevealWhen(failureRef, failure);
  useRevealWhen(conflictRef, conflict);

  const changed = changedRoomFields(base, values);
  const { blocker, allowLeaving } = useUnsavedChanges(changed.length > 0);
  const newer = latest.version > base.version ? latest : null;
  const changedSince = newer === null ? [] : changedRoomFields(base, roomFormValues(newer));

  const submit = () => {
    if (submitting.current || conflict) {
      return;
    }
    const found = validateRoomForm(values);
    setErrors(found);
    setOtherErrors([]);
    setNothingToSave(false);
    if (hasRoomErrors(found)) {
      setFailure(roomFormProblem(found));
      return;
    }
    setFailure(null);
    if (changed.length === 0) {
      setNothingToSave(true);
      return;
    }
    submitting.current = true;
    save.mutate(updateRequestOf(base, values), {
      onSuccess: (room) => {
        allowLeaving();
        notify({ title: 'Room saved', message: `${room.code} is now at version ${String(room.version)}.` });
        void navigate(`/admin/rooms/${String(room.id)}`);
      },
      onError: (error) => {
        if (isApiError(error) && error.code === 'OPTIMISTIC_LOCK_CONFLICT') {
          setConflict(true);
          return;
        }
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

  const loadLatest = () => {
    setBase(latest);
    setValues(roomFormValues(latest));
    setConflict(false);
    setErrors({});
    setFailure(null);
    setOtherErrors([]);
  };

  return (
    <>
      <PageHeader
        eyebrow={
          <Breadcrumbs
            items={[
              { label: 'Administration', to: '/admin' },
              { label: 'Rooms', to: '/admin/rooms' },
              { label: base.code, to: `/admin/rooms/${String(base.id)}` },
              { label: 'Edit' },
            ]}
          />
        }
        title={`Edit ${base.name}`}
        description={`Editing version ${String(base.version)}. Only the fields you change are sent, with this version, so a change saved by someone else in the meantime is never overwritten.`}
      />
      {conflict && (
        <div ref={conflictRef} tabIndex={-1} style={{ marginBottom: 'var(--space-5)' }}>
          <Alert
            tone="warning"
            title="This room changed while you were editing"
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
            <p>
              Someone saved a newer version of {base.code} after you opened version {base.version}, so your
              changes weren’t saved.
              {newer === null
                ? ' Reading the latest version…'
                : ` The latest is version ${String(newer.version)}${
                    changedSince.length > 0
                      ? `, with changes to: ${changedSince.map((field) => ROOM_FIELD_LABELS[field]).join(', ')}`
                      : ''
                  }.`}
            </p>
            <p>
              Loading it replaces the form with its values: note any of your changes you still need first.
            </p>
          </Alert>
        </div>
      )}
      <Card as="section" aria-labelledby="room-form-heading">
        <CardHeader
          titleId="room-form-heading"
          title="Room details"
          description="The status, active or not, is changed on the room’s page."
        />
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
          {nothingToSave && (
            <div style={{ marginBottom: 'var(--space-4)' }}>
              <Alert tone="info" title="Nothing to save">
                Every field still has version {base.version}’s value.
              </Alert>
            </div>
          )}
          <RoomFormFields
            mode="edit"
            values={values}
            errors={errors}
            disabled={save.isPending}
            onChange={(next) => {
              setValues(next);
              setNothingToSave(false);
            }}
          />
          <div className={styles.formActions}>
            <ButtonLink to={`/admin/rooms/${String(base.id)}`} variant="secondary">
              Cancel
            </ButtonLink>
            <Button type="submit" variant="primary" loading={save.isPending} disabled={conflict}>
              Save changes
            </Button>
          </div>
        </form>
      </Card>
      <LeaveDialog blocker={blocker}>
        Your changes to {base.code} haven’t been saved. If you leave, they’re lost.
      </LeaveDialog>
    </>
  );
}
