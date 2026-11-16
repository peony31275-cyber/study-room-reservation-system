import { Fragment, useState } from 'react';
import { useSearchParams } from 'react-router';
import type { Temporal } from 'temporal-polyfill';
import type { AdminReservation } from '../../api/admin';
import { useAdminReservationsQuery, useAdminRoomQuery, useAllAdminRoomsQuery } from '../../api/adminQueries';
import type { ReservationSort } from '../../api/reservations';
import { RESERVATION_STATUSES, type ReservationStatus } from '../../api/types';
import { Breadcrumbs } from '../../components/ui/Breadcrumbs';
import { Button } from '../../components/ui/Button';
import { Alert, EmptyState, ErrorState, LoadingState } from '../../components/ui/feedback';
import { Checkbox, FieldGroup, SelectField, TextField } from '../../components/ui/form';
import { Icon } from '../../components/ui/Icon';
import { PageHeader } from '../../components/ui/layout';
import { Pagination } from '../../components/ui/Pagination';
import table from '../../components/ui/Table.module.css';
import { CancelReservationDialog } from '../../features/admin/CancelReservationDialog';
import {
  ADMIN_RESERVATION_SORTS,
  filtersFromParams,
  filtersToParams,
  hasReservationFilters,
  searchOf,
  WHEN_FILTERS,
  type AdminReservationFilters,
  type WhenFilter,
} from '../../features/admin/reservationFilters';
import { canCancelAsAdmin, cancelledByText, whyNotCancellable } from '../../features/admin/reservationNotes';
import { idFromParam } from '../../features/admin/routeIds';
import { STATUS_META } from '../../features/reservations/status';
import { StatusBadge } from '../../features/reservations/StatusBadge';
import { useDocumentTitle } from '../../hooks/useDocumentTitle';
import { useNow } from '../../hooks/useNow';
import { formatDateTime, formatShortDate, formatTimeRange } from '../../time/format';
import { fromApiInstant, now as currentInstant } from '../../time/libraryTime';
import page from '../Page.module.css';
import styles from './Admin.module.css';

const CLEARED: Partial<AdminReservationFilters> = {
  statuses: [],
  roomId: undefined,
  seatId: undefined,
  userId: undefined,
  when: 'any',
  fromDate: undefined,
  toDate: undefined,
  page: 0,
};

function ReservationDetails({
  reservation,
  at,
  onlyThisStudent,
}: {
  readonly reservation: AdminReservation;
  readonly at: Temporal.Instant;
  /** Narrows the list to the reservation's owner; undefined when it's narrowed to them already. */
  readonly onlyThisStudent?: () => void;
}) {
  const why = whyNotCancellable(reservation, at);
  const cancelledBy = cancelledByText(reservation);
  const name = reservation.owner.fullName ?? `account #${String(reservation.owner.id)}`;
  return (
    <div className={styles.stack}>
      <dl className={page.details}>
        <dt>Status</dt>
        <dd>
          {STATUS_META[reservation.status].label}: {STATUS_META[reservation.status].description}
        </dd>
        <dt>Student</dt>
        <dd>
          {reservation.owner.fullName ?? 'Unknown'} · {reservation.owner.email ?? 'no email'} · account #
          {reservation.owner.id}
        </dd>
        <dt>Seat</dt>
        <dd>
          {reservation.seat.label} (seat #{reservation.seat.id}) in {reservation.room.name},{' '}
          {reservation.room.code}, floor {reservation.room.floor}
        </dd>
        <dt>Booked</dt>
        <dd>{formatDateTime(fromApiInstant(reservation.createdAt))}</dd>
        <dt>Last changed</dt>
        <dd>
          {formatDateTime(fromApiInstant(reservation.updatedAt))} (version {reservation.version})
        </dd>
        {reservation.checkedInAt !== null && (
          <>
            <dt>Checked in</dt>
            <dd>{formatDateTime(fromApiInstant(reservation.checkedInAt))}</dd>
          </>
        )}
        {reservation.cancelledAt !== null && (
          <>
            <dt>Cancelled</dt>
            <dd>
              {formatDateTime(fromApiInstant(reservation.cancelledAt))}
              {cancelledBy === null ? '' : `, ${cancelledBy}`}
            </dd>
          </>
        )}
        {reservation.cancellationReason !== null && (
          <>
            <dt>Reason</dt>
            <dd>{reservation.cancellationReason}</dd>
          </>
        )}
        <dt>Cancellation</dt>
        <dd>
          {why === null
            ? 'An administrator can cancel it, even after the student’s own cutoff or once it has started.'
            : `Not possible. ${why}`}
        </dd>
      </dl>
      {onlyThisStudent !== undefined && (
        <div>
          <Button variant="secondary" size="sm" onClick={onlyThisStudent}>
            Show only {name}’s reservations
          </Button>
        </div>
      )}
    </div>
  );
}

/**
 * GET /api/v1/admin/reservations with every filter the backend has (status, room, seat, student, a time
 * window), its sorting and paging; the URL holds the search. There's no admin endpoint for one reservation,
 * so each row expands to show what the list returned. Cancelling one is DELETE /api/v1/admin/reservations/{id}.
 */
export function AdminReservationsPage() {
  useDocumentTitle('Reservations · Administration');
  const [params, setParams] = useSearchParams();
  const filters = filtersFromParams(params);
  // "Not ended yet" and "today" are counted from when the page opened, so the ticking clock doesn't refetch.
  const [openedAt] = useState(() => currentInstant());
  const clock = useNow(30_000);
  const { search, problem } = searchOf(filters, openedAt);
  const reservations = useAdminReservationsQuery(search);
  const rooms = useAllAdminRoomsQuery();
  const selectedRoom = useAdminRoomQuery(filters.roomId);
  const [expanded, setExpanded] = useState<ReadonlySet<number>>(() => new Set());
  const [cancelling, setCancelling] = useState<AdminReservation | null>(null);

  const update = (next: Partial<AdminReservationFilters>) => {
    setParams(filtersToParams({ ...filters, page: 0, ...next }));
  };
  const toggleStatus = (status: ReservationStatus, checked: boolean) => {
    update({
      statuses: checked
        ? RESERVATION_STATUSES.filter((item) => item === status || filters.statuses.includes(item))
        : filters.statuses.filter((item) => item !== status),
    });
  };
  const toggleDetails = (id: number) => {
    setExpanded((current) => {
      const next = new Set(current);
      if (next.has(id)) {
        next.delete(id);
      } else {
        next.add(id);
      }
      return next;
    });
  };

  const data = reservations.data;
  const first = data === undefined ? 0 : data.page * data.size + 1;
  const last = data === undefined ? 0 : data.page * data.size + data.content.length;
  const filtered = hasReservationFilters(filters);
  const student =
    filters.userId === undefined
      ? null
      : (data?.content.find((item) => item.owner.id === filters.userId)?.owner.fullName ??
        `account #${String(filters.userId)}`);
  const roomOptions = rooms.data?.rooms ?? [];
  const knownRoom = roomOptions.some((room) => room.id === filters.roomId);

  return (
    <>
      <PageHeader
        eyebrow={
          <Breadcrumbs items={[{ label: 'Administration', to: '/admin' }, { label: 'Reservations' }]} />
        }
        title="Reservations"
        description="Every student’s reservations, of every status, with their owners. Cancelling one keeps it as history."
      />
      <form
        className={styles.filterBar}
        aria-label="Reservation filters"
        onSubmit={(event) => {
          event.preventDefault();
        }}
      >
        <div className={styles.filterWide}>
          <FieldGroup legend="Status">
            <div className={styles.checkRow}>
              {RESERVATION_STATUSES.map((status) => (
                <Checkbox
                  key={status}
                  label={STATUS_META[status].label}
                  checked={filters.statuses.includes(status)}
                  onChange={(event) => {
                    toggleStatus(status, event.target.checked);
                  }}
                />
              ))}
            </div>
          </FieldGroup>
        </div>
        <SelectField
          label="Room"
          value={filters.roomId === undefined ? '' : String(filters.roomId)}
          onChange={(event) => {
            const roomId = idFromParam(event.target.value) ?? undefined;
            update({ roomId, seatId: undefined });
          }}
        >
          <option value="">{rooms.isPending ? 'Any room (loading the list…)' : 'Any room'}</option>
          {filters.roomId !== undefined && !knownRoom && (
            <option value={String(filters.roomId)}>Room #{filters.roomId}</option>
          )}
          {roomOptions.map((room) => (
            <option key={room.id} value={String(room.id)}>
              {room.code} · {room.name}
              {room.active ? '' : ' (inactive)'}
            </option>
          ))}
        </SelectField>
        <SelectField
          label="Seat"
          value={filters.seatId === undefined ? '' : String(filters.seatId)}
          disabled={filters.roomId === undefined}
          hint={filters.roomId === undefined ? 'Choose a room first.' : undefined}
          onChange={(event) => {
            update({ seatId: idFromParam(event.target.value) ?? undefined });
          }}
        >
          <option value="">Any seat</option>
          {selectedRoom.data?.seats.map((seat) => (
            <option key={seat.id} value={String(seat.id)}>
              {seat.label}
              {seat.active ? '' : ' (retired)'}
            </option>
          ))}
        </SelectField>
        <SelectField
          label="When"
          value={filters.when}
          onChange={(event) => {
            update({ when: event.target.value as WhenFilter });
          }}
        >
          {WHEN_FILTERS.map((item) => (
            <option key={item.value} value={item.value}>
              {item.label}
            </option>
          ))}
        </SelectField>
        {filters.when === 'range' && (
          <>
            <TextField
              label="From"
              type="date"
              value={filters.fromDate ?? ''}
              onChange={(event) => {
                update({ fromDate: event.target.value === '' ? undefined : event.target.value });
              }}
            />
            <TextField
              label="To"
              type="date"
              value={filters.toDate ?? ''}
              onChange={(event) => {
                update({ toDate: event.target.value === '' ? undefined : event.target.value });
              }}
            />
          </>
        )}
        <SelectField
          label="Order"
          value={filters.sort}
          onChange={(event) => {
            update({ sort: event.target.value as ReservationSort });
          }}
        >
          {ADMIN_RESERVATION_SORTS.map((sort) => (
            <option key={sort.value} value={sort.value}>
              {sort.label}
            </option>
          ))}
        </SelectField>
        {filtered && (
          <div className={styles.filterButton}>
            <Button
              variant="ghost"
              onClick={() => {
                update(CLEARED);
              }}
            >
              Clear filters
            </Button>
          </div>
        )}
      </form>
      {student !== null && (
        <div className={styles.chipRow}>
          <span className={styles.filterChip}>
            Student: {student}
            <button
              type="button"
              onClick={() => {
                update({ userId: undefined });
              }}
            >
              <Icon name="x" size={14} />
              <span className="visually-hidden">Show every student’s reservations</span>
            </button>
          </span>
        </div>
      )}
      <section aria-labelledby="results-heading">
        <div className={styles.toolbar}>
          <h2 id="results-heading" className={styles.count} aria-live="polite">
            {data === undefined || problem !== null
              ? 'Reservations'
              : data.totalElements === 0
                ? 'No reservations'
                : `${String(data.totalElements)} ${data.totalElements === 1 ? 'reservation' : 'reservations'}${
                    data.totalPages > 1 ? ` · showing ${String(first)}–${String(last)}` : ''
                  }`}
          </h2>
        </div>
        {problem !== null && (
          <Alert tone="warning" title="Check the dates">
            {problem}
          </Alert>
        )}
        {problem === null && reservations.isPending && <LoadingState label="Loading reservations…" />}
        {problem === null && reservations.isError && (
          <ErrorState
            error={reservations.error}
            onRetry={() => void reservations.refetch()}
            retrying={reservations.isFetching}
          />
        )}
        {problem === null && data?.content.length === 0 && !reservations.isError && (
          <EmptyState
            icon="calendar"
            title={filtered ? 'No reservations match these filters' : 'No reservations yet'}
            action={
              filtered ? (
                <Button
                  variant="secondary"
                  onClick={() => {
                    update(CLEARED);
                  }}
                >
                  Clear filters
                </Button>
              ) : undefined
            }
          >
            {filtered ? 'Try other filters.' : 'Students’ bookings appear here, of every status.'}
          </EmptyState>
        )}
        {problem === null && data !== undefined && data.content.length > 0 && (
          <>
            <div className={table.scroll}>
              <table
                className={reservations.isPlaceholderData ? `${table.table} ${table.updating}` : table.table}
                aria-busy={reservations.isPlaceholderData}
              >
                <caption className="visually-hidden">Reservations</caption>
                <thead>
                  <tr>
                    <th scope="col">Reservation</th>
                    <th scope="col">When</th>
                    <th scope="col">Room and seat</th>
                    <th scope="col" className={table.hideSmall}>
                      Student
                    </th>
                    <th scope="col">
                      <span className="visually-hidden">Actions</span>
                    </th>
                  </tr>
                </thead>
                <tbody>
                  {data.content.map((reservation) => {
                    const start = fromApiInstant(reservation.startTime);
                    const end = fromApiInstant(reservation.endTime);
                    const open = expanded.has(reservation.id);
                    const detailsId = `reservation-details-${String(reservation.id)}`;
                    const name = reservation.owner.fullName ?? `Account #${String(reservation.owner.id)}`;
                    return (
                      <Fragment key={reservation.id}>
                        <tr>
                          <th scope="row">
                            <div className={table.primary}>
                              <span>#{reservation.id}</span>{' '}
                              <span>
                                <StatusBadge status={reservation.status} />
                              </span>{' '}
                              <span className={`${table.secondary} ${table.smallOnly}`}>{name}</span>
                            </div>
                          </th>
                          <td>
                            <div className={table.primary}>
                              <span>{formatShortDate(start.toPlainDate())}</span>{' '}
                              <span className={table.secondary}>{formatTimeRange(start, end)}</span>
                            </div>
                          </td>
                          <td>
                            <div className={table.primary}>
                              <span>
                                {reservation.room.name} ({reservation.room.code})
                              </span>{' '}
                              <span className={table.secondary}>Seat {reservation.seat.label}</span>
                            </div>
                          </td>
                          <td className={table.hideSmall}>
                            <div className={table.primary}>
                              <span>{name}</span>{' '}
                              <span className={table.secondary}>{reservation.owner.email ?? ''}</span>
                            </div>
                          </td>
                          <td className={table.actions}>
                            {canCancelAsAdmin(reservation, clock) && (
                              <Button
                                variant="ghost"
                                size="sm"
                                onClick={() => {
                                  setCancelling(reservation);
                                }}
                              >
                                Cancel <span className="visually-hidden">reservation #{reservation.id}</span>
                              </Button>
                            )}
                            <Button
                              variant="ghost"
                              size="sm"
                              aria-expanded={open}
                              aria-controls={detailsId}
                              onClick={() => {
                                toggleDetails(reservation.id);
                              }}
                            >
                              Details{' '}
                              <span className="visually-hidden">of reservation #{reservation.id}</span>
                            </Button>
                          </td>
                        </tr>
                        {open && (
                          <tr className={table.detailsRow} id={detailsId}>
                            <td colSpan={5}>
                              <ReservationDetails
                                reservation={reservation}
                                at={clock}
                                onlyThisStudent={
                                  filters.userId === reservation.owner.id
                                    ? undefined
                                    : () => {
                                        update({ userId: reservation.owner.id });
                                      }
                                }
                              />
                            </td>
                          </tr>
                        )}
                      </Fragment>
                    );
                  })}
                </tbody>
              </table>
            </div>
            <Pagination
              page={data.page}
              totalPages={data.totalPages}
              label="Reservation pages"
              onPageChange={(next) => {
                setParams(filtersToParams({ ...filters, page: next }));
                window.scrollTo({ top: 0 });
              }}
            />
          </>
        )}
      </section>
      {cancelling !== null && (
        <CancelReservationDialog
          key={cancelling.id}
          reservation={cancelling}
          onClose={() => {
            setCancelling(null);
          }}
        />
      )}
    </>
  );
}
