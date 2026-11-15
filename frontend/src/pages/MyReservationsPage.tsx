import { useState } from 'react';
import { Link, useSearchParams } from 'react-router';
import { useMyReservationsQuery } from '../api/queries';
import type { ReservationSearch, ReservationSort } from '../api/reservations';
import { RESERVATION_STATUSES, type ReservationStatus } from '../api/types';
import { ButtonLink } from '../components/ui/Button';
import { EmptyState, ErrorState, LoadingState } from '../components/ui/feedback';
import { Checkbox, FieldGroup, SelectField } from '../components/ui/form';
import { PageHeader } from '../components/ui/layout';
import { Pagination } from '../components/ui/Pagination';
import { bookingRules } from '../config';
import { ReservationActions } from '../features/reservations/ReservationActions';
import { ReservationSummary } from '../features/reservations/ReservationSummary';
import { STATUS_META } from '../features/reservations/status';
import { useDocumentTitle } from '../hooks/useDocumentTitle';
import { useNow } from '../hooks/useNow';
import { now as currentInstant, toApiTimestamp } from '../time/libraryTime';
import styles from './Page.module.css';

type View = 'upcoming' | 'past' | 'all';

const VIEWS: readonly { value: View; label: string }[] = [
  { value: 'upcoming', label: 'Upcoming' },
  { value: 'past', label: 'Past & cancelled' },
  { value: 'all', label: 'All' },
];

const ALL_SORTS: readonly { value: ReservationSort; label: string }[] = [
  { value: 'startTime,desc', label: 'Latest first' },
  { value: 'startTime,asc', label: 'Earliest first' },
  { value: 'createdAt,desc', label: 'Most recently booked' },
];

const PAGE_SIZE = 10;

function viewOf(params: URLSearchParams): View {
  const view = params.get('view');
  return view === 'past' || view === 'all' ? view : 'upcoming';
}

function pageOf(params: URLSearchParams): number {
  const page = params.get('page');
  return page !== null && /^\d+$/.test(page) ? Math.min(Number(page), 10_000) : 0;
}

/**
 * The student's reservations, by GET /api/v1/reservations/my with the backend's own filters: status, a time
 * window, sorting and paging. "Upcoming" is confirmed or checked in, ending after now; "Past & cancelled"
 * is completed, no-show and cancelled; "All" can narrow by status.
 */
export function MyReservationsPage() {
  useDocumentTitle('My reservations');
  const now = useNow(30_000);
  const [params, setParams] = useSearchParams();
  const [from] = useState(() => toApiTimestamp(currentInstant().toZonedDateTimeISO(bookingRules.timeZone)));
  const view = viewOf(params);
  const page = pageOf(params);
  const statuses = params
    .getAll('status')
    .filter((status): status is ReservationStatus =>
      (RESERVATION_STATUSES as readonly string[]).includes(status),
    );
  const sortParam = params.get('sort');
  const allSort = ALL_SORTS.find((sort) => sort.value === sortParam)?.value ?? 'startTime,desc';

  const search: ReservationSearch =
    view === 'upcoming'
      ? { statuses: ['CONFIRMED', 'CHECKED_IN'], from, page, size: PAGE_SIZE, sort: 'startTime,asc' }
      : view === 'past'
        ? { statuses: ['COMPLETED', 'NO_SHOW', 'CANCELLED'], page, size: PAGE_SIZE, sort: 'startTime,desc' }
        : { statuses, page, size: PAGE_SIZE, sort: allSort };
  const reservations = useMyReservationsQuery(search);

  const setPage = (next: number) => {
    const updated = new URLSearchParams(params);
    if (next > 0) {
      updated.set('page', String(next));
    } else {
      updated.delete('page');
    }
    setParams(updated);
    window.scrollTo({ top: 0 });
  };

  const toggleStatus = (status: ReservationStatus, checked: boolean) => {
    const updated = new URLSearchParams(params);
    updated.delete('status');
    updated.delete('page');
    const next = checked
      ? RESERVATION_STATUSES.filter((item) => item === status || statuses.includes(item))
      : statuses.filter((item) => item !== status);
    for (const item of next) {
      updated.append('status', item);
    }
    setParams(updated);
  };

  const data = reservations.data;
  return (
    <>
      <PageHeader
        title="My reservations"
        description="Your bookings, including cancelled ones and no-shows: nothing is ever deleted."
        actions={
          <ButtonLink to="/rooms" variant="primary">
            Book a seat
          </ButtonLink>
        }
      />
      <nav aria-label="Reservation views">
        <ul className={styles.tabs}>
          {VIEWS.map((item) => (
            <li key={item.value}>
              <Link
                to={item.value === 'upcoming' ? '/reservations' : `/reservations?view=${item.value}`}
                className={item.value === view ? `${styles.tab} ${styles.tabActive}` : styles.tab}
                aria-current={item.value === view ? 'page' : undefined}
              >
                {item.label}
              </Link>
            </li>
          ))}
        </ul>
      </nav>
      {view === 'all' && (
        <div className={styles.inlineFilters}>
          <FieldGroup legend="Status">
            <div className={styles.checkboxes}>
              {RESERVATION_STATUSES.map((status) => (
                <Checkbox
                  key={status}
                  label={STATUS_META[status].label}
                  checked={statuses.includes(status)}
                  onChange={(event) => {
                    toggleStatus(status, event.target.checked);
                  }}
                />
              ))}
            </div>
          </FieldGroup>
          <SelectField
            label="Order"
            value={allSort}
            onChange={(event) => {
              const updated = new URLSearchParams(params);
              updated.set('sort', event.target.value);
              updated.delete('page');
              setParams(updated);
            }}
          >
            {ALL_SORTS.map((sort) => (
              <option key={sort.value} value={sort.value}>
                {sort.label}
              </option>
            ))}
          </SelectField>
        </div>
      )}
      {reservations.isPending && <LoadingState label="Loading your reservations…" />}
      {reservations.isError && (
        <ErrorState
          error={reservations.error}
          onRetry={() => void reservations.refetch()}
          retrying={reservations.isFetching}
        />
      )}
      {data?.content.length === 0 && (
        <EmptyState
          icon="calendar"
          title={
            view === 'upcoming'
              ? 'No upcoming reservations'
              : view === 'past'
                ? 'No past reservations yet'
                : 'No reservations match'
          }
          action={
            view === 'upcoming' ? (
              <ButtonLink to="/rooms" variant="primary">
                Browse rooms
              </ButtonLink>
            ) : undefined
          }
        >
          {view === 'upcoming'
            ? 'When you book a seat, it shows here until it ends.'
            : view === 'past'
              ? 'Completed, cancelled and missed reservations show here.'
              : 'Try selecting other statuses.'}
        </EmptyState>
      )}
      {data !== undefined && data.content.length > 0 && (
        <>
          <p className={styles.muted} aria-live="polite">
            {data.totalElements} {data.totalElements === 1 ? 'reservation' : 'reservations'}
          </p>
          <ul
            className={reservations.isPlaceholderData ? `${styles.list} ${styles.updating}` : styles.list}
            aria-busy={reservations.isPlaceholderData}
            style={{ marginTop: 'var(--space-3)' }}
          >
            {data.content.map((reservation) => (
              <li key={reservation.id}>
                <ReservationSummary
                  reservation={reservation}
                  actions={<ReservationActions reservation={reservation} now={now} compact />}
                />
              </li>
            ))}
          </ul>
          <Pagination
            page={data.page}
            totalPages={data.totalPages}
            onPageChange={setPage}
            label="Reservation pages"
          />
        </>
      )}
    </>
  );
}
