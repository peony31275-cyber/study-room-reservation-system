import { useRef, useState } from 'react';
import { Link } from 'react-router';
import type { AdminRoomDetails, AdminSeat } from '../../api/admin';
import { isApiError } from '../../api/ApiError';
import { useUpdateSeat } from '../../api/adminQueries';
import { describeError, type ErrorDescription, type ErrorOverrides } from '../../api/errorMessages';
import { Button } from '../../components/ui/Button';
import { ConfirmDialog } from '../../components/ui/ConfirmDialog';
import { Alert, EmptyState } from '../../components/ui/feedback';
import { Icon } from '../../components/ui/Icon';
import { Badge, Card, CardHeader } from '../../components/ui/layout';
import { useNotify } from '../../components/ui/notify';
import table from '../../components/ui/Table.module.css';
import styles from '../../pages/admin/Admin.module.css';
import { AddSeatsPanel } from './AddSeatsPanel';
import { blockingReservationsPath } from './adminLinks';
import { SeatEditDialog } from './SeatEditDialog';

const SEAT_ERRORS: ErrorOverrides = {
  OPTIMISTIC_LOCK_CONFLICT: {
    title: 'The seat changed in the meantime',
    message:
      'Someone else changed this seat after the page loaded it, so nothing was changed. The table now shows its latest version: check it, then try again.',
  },
};

function YesNo({ value }: { readonly value: boolean }) {
  return value ? <span className={styles.yes}>Yes</span> : <span className={styles.no}>No</span>;
}

/**
 * A room's seats, retired ones included, from GET /api/v1/admin/rooms/{id}: adding them in batches, editing
 * one, retiring one (after a confirmation; the server refuses while it has reservations that haven't
 * ended) and putting one back in service. Seats are never deleted or moved to another room.
 */
export function SeatsSection({ room }: { readonly room: AdminRoomDetails }) {
  const update = useUpdateSeat(room.id);
  const notify = useNotify();
  const [adding, setAdding] = useState(false);
  const [editingId, setEditingId] = useState<number | null>(null);
  const [retiringId, setRetiringId] = useState<number | null>(null);
  const [failure, setFailure] = useState<{
    code: string;
    seat: AdminSeat;
    description: ErrorDescription;
  } | null>(null);
  const submitting = useRef(false);
  const editing = room.seats.find((seat) => seat.id === editingId) ?? null;
  const retiring = room.seats.find((seat) => seat.id === retiringId) ?? null;

  const changeStatus = (seat: AdminSeat, active: boolean) => {
    if (submitting.current) {
      return;
    }
    submitting.current = true;
    setFailure(null);
    update.mutate(
      { seatId: seat.id, request: { active, version: seat.version } },
      {
        onSuccess: (saved) => {
          setRetiringId(null);
          notify(
            active
              ? { title: `Seat ${saved.label} is back in service`, message: 'Students can book it again.' }
              : {
                  title: `Seat ${saved.label} retired`,
                  message: 'Students can’t book it any more; its history stays.',
                },
          );
        },
        onError: (error) => {
          setRetiringId(null);
          setFailure({
            code: isApiError(error) ? error.code : '',
            seat,
            description: describeError(error, SEAT_ERRORS),
          });
        },
        onSettled: () => {
          submitting.current = false;
        },
      },
    );
  };

  const retired = room.totalSeats - room.activeSeats;
  return (
    <Card as="section" aria-labelledby="seats-heading">
      <CardHeader
        titleId="seats-heading"
        title="Seats"
        description={`${String(room.activeSeats)} in service · ${String(retired)} retired`}
        actions={
          adding ? undefined : (
            <Button
              variant="secondary"
              size="sm"
              icon={<Icon name="plus" size={16} />}
              onClick={() => {
                setFailure(null);
                setAdding(true);
              }}
            >
              Add seats
            </Button>
          )
        }
      />
      {failure !== null && (
        <div style={{ marginBottom: 'var(--space-4)' }}>
          <Alert tone="danger" title={`Seat ${failure.seat.label}: ${failure.description.title}`}>
            {failure.description.message}
            {failure.code === 'SEAT_HAS_ACTIVE_RESERVATIONS' && (
              <>
                {' '}
                <Link to={blockingReservationsPath({ roomId: room.id, seatId: failure.seat.id })}>
                  See the reservations that block it
                </Link>
              </>
            )}
          </Alert>
        </div>
      )}
      {adding && (
        <AddSeatsPanel
          room={room}
          onClose={() => {
            setAdding(false);
          }}
        />
      )}
      {room.seats.length === 0 ? (
        adding ? null : (
          <EmptyState icon="seat" title="No seats yet">
            Students can only book seats in service: add this room’s seats.
          </EmptyState>
        )
      ) : (
        <div className={table.scroll}>
          <table className={table.table}>
            <caption className="visually-hidden">Seats of {room.code}, in label order</caption>
            <thead>
              <tr>
                <th scope="col">Seat</th>
                <th scope="col">Power outlet</th>
                <th scope="col">By a window</th>
                <th scope="col">Status</th>
                <th scope="col" className={table.hideSmall}>
                  Version
                </th>
                <th scope="col">
                  <span className="visually-hidden">Actions</span>
                </th>
              </tr>
            </thead>
            <tbody>
              {room.seats.map((seat) => (
                <tr key={seat.id}>
                  <th scope="row">
                    <span className={seat.active ? styles.seatLabel : styles.retired}>{seat.label}</span>
                  </th>
                  <td>
                    <YesNo value={seat.hasPowerOutlet} />
                  </td>
                  <td>
                    <YesNo value={seat.nearWindow} />
                  </td>
                  <td>
                    <Badge tone={seat.active ? 'green' : 'neutral'}>
                      {seat.active ? 'In service' : 'Retired'}
                    </Badge>
                  </td>
                  <td className={`${table.hideSmall} ${table.numeric}`}>{seat.version}</td>
                  <td className={table.actions}>
                    <Button
                      variant="ghost"
                      size="sm"
                      onClick={() => {
                        setFailure(null);
                        setEditingId(seat.id);
                      }}
                    >
                      Edit <span className="visually-hidden">seat {seat.label}</span>
                    </Button>
                    {seat.active ? (
                      <Button
                        variant="ghost"
                        size="sm"
                        disabled={update.isPending}
                        onClick={() => {
                          setFailure(null);
                          setRetiringId(seat.id);
                        }}
                      >
                        Retire <span className="visually-hidden">seat {seat.label}</span>
                      </Button>
                    ) : (
                      <Button
                        variant="ghost"
                        size="sm"
                        loading={update.isPending && update.variables.seatId === seat.id}
                        disabled={update.isPending}
                        onClick={() => {
                          changeStatus(seat, true);
                        }}
                      >
                        Reinstate <span className="visually-hidden">seat {seat.label}</span>
                      </Button>
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      {editing !== null && (
        <SeatEditDialog
          key={editing.id}
          room={room}
          seat={editing}
          onClose={() => {
            setEditingId(null);
          }}
        />
      )}
      <ConfirmDialog
        open={retiring !== null}
        title={`Retire seat ${retiring?.label ?? ''}?`}
        confirmLabel="Retire seat"
        cancelLabel="Keep it in service"
        tone="danger"
        pending={update.isPending}
        onConfirm={() => {
          if (retiring !== null) {
            changeStatus(retiring, false);
          }
        }}
        onCancel={() => {
          setRetiringId(null);
        }}
      >
        <p>
          Students won’t be able to book it. Nothing is deleted: its history stays, and it can be put back in
          service later.
        </p>
        <p style={{ marginTop: 'var(--space-3)' }}>
          If it has a confirmed or checked-in reservation that hasn’t ended, the server refuses: reservations
          are never cancelled automatically.
        </p>
      </ConfirmDialog>
    </Card>
  );
}
