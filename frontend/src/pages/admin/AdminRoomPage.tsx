import { Link, useParams } from 'react-router';
import type { AdminRoomDetails } from '../../api/admin';
import { isApiError } from '../../api/ApiError';
import { useAdminRoomQuery } from '../../api/adminQueries';
import { Breadcrumbs } from '../../components/ui/Breadcrumbs';
import { ButtonLink } from '../../components/ui/Button';
import { ErrorState, LoadingState } from '../../components/ui/feedback';
import { Icon } from '../../components/ui/Icon';
import { Badge, Card, CardHeader, PageHeader } from '../../components/ui/layout';
import { blockingReservationsPath, roomReservationsPath } from '../../features/admin/adminLinks';
import { RoomStatusCard } from '../../features/admin/RoomStatusCard';
import { idFromParam } from '../../features/admin/routeIds';
import { SeatsSection } from '../../features/admin/SeatsSection';
import { AMENITY_LABELS, floorLabel, ROOM_TYPE_LABELS } from '../../features/rooms/labels';
import { useDocumentTitle } from '../../hooks/useDocumentTitle';
import { formatDateTime, formatPlainTime } from '../../time/format';
import { fromApiInstant, parseLocalTime } from '../../time/libraryTime';
import page from '../Page.module.css';
import styles from './Admin.module.css';
import { AdminRoomNotFound } from './AdminRoomNotFound';

/** GET /api/v1/admin/rooms/{id}: one room, active or not, with every seat; its status and seats are managed here. */
export function AdminRoomPage() {
  const id = idFromParam(useParams().roomId);
  if (id === null) {
    return <AdminRoomNotFound />;
  }
  return <RoomLoader key={id} id={id} />;
}

function RoomLoader({ id }: { readonly id: number }) {
  const room = useAdminRoomQuery(id);
  useDocumentTitle(room.data === undefined ? 'Room · Administration' : `${room.data.code} · Administration`);
  if (room.isError && isApiError(room.error) && room.error.status === 404) {
    return <AdminRoomNotFound />;
  }
  if (room.isError) {
    return (
      <>
        <PageHeader
          eyebrow={
            <Breadcrumbs
              items={[
                { label: 'Administration', to: '/admin' },
                { label: 'Rooms', to: '/admin/rooms' },
              ]}
            />
          }
          title="Room"
        />
        <ErrorState error={room.error} onRetry={() => void room.refetch()} retrying={room.isFetching} />
      </>
    );
  }
  if (room.isPending) {
    return <LoadingState label="Loading the room…" />;
  }
  return <RoomView room={room.data} />;
}

function RoomView({ room }: { readonly room: AdminRoomDetails }) {
  const opens = formatPlainTime(parseLocalTime(room.openingHours.opensAt));
  const closes = formatPlainTime(parseLocalTime(room.openingHours.closesAt));
  return (
    <>
      <PageHeader
        eyebrow={
          <Breadcrumbs
            items={[
              { label: 'Administration', to: '/admin' },
              { label: 'Rooms', to: '/admin/rooms' },
              { label: room.code },
            ]}
          />
        }
        title={room.name}
        description={
          <span className={styles.facts}>
            <Badge tone={room.active ? 'green' : 'amber'}>{room.active ? 'Active' : 'Inactive'}</Badge>
            <span>
              <Icon name="door" size={16} /> {room.code}
            </span>
            <span>
              <Icon name="floor" size={16} /> {floorLabel(room.floor)}
            </span>
            <span>
              <Icon name="clock" size={16} /> {opens} – {closes}
            </span>
            <span>Version {room.version}</span>
          </span>
        }
        actions={
          <ButtonLink
            to={`/admin/rooms/${String(room.id)}/edit`}
            variant="primary"
            icon={<Icon name="pencil" size={18} />}
          >
            Edit details
          </ButtonLink>
        }
      />
      <div className={page.withSidebar}>
        <div className={page.stack}>
          <Card as="section" aria-labelledby="details-heading">
            <CardHeader titleId="details-heading" title="Details" />
            <dl className={page.details}>
              <dt>Code</dt>
              <dd>{room.code}</dd>
              <dt>Name</dt>
              <dd>{room.name}</dd>
              <dt>Floor</dt>
              <dd>{room.floor}</dd>
              <dt>Type</dt>
              <dd>{ROOM_TYPE_LABELS[room.roomType]}</dd>
              <dt>Opening hours</dt>
              <dd>
                {opens} – {closes}, library time
              </dd>
              <dt>Amenities</dt>
              <dd>
                {room.amenities.length === 0
                  ? 'None'
                  : room.amenities.map((amenity) => AMENITY_LABELS[amenity]).join(', ')}
              </dd>
              <dt>Description</dt>
              <dd style={{ whiteSpace: 'pre-line', fontWeight: room.description === null ? 400 : undefined }}>
                {room.description ?? 'None'}
              </dd>
              <dt>Created</dt>
              <dd>{formatDateTime(fromApiInstant(room.createdAt))}</dd>
              <dt>Last changed</dt>
              <dd>
                {formatDateTime(fromApiInstant(room.updatedAt))} (version {room.version})
              </dd>
            </dl>
          </Card>
          <SeatsSection room={room} />
        </div>
        <aside className={page.stack} aria-label="Status and reservations">
          <RoomStatusCard room={room} />
          <Card as="section" aria-labelledby="room-reservations-heading">
            <CardHeader titleId="room-reservations-heading" title="Reservations" />
            <div className={styles.stack}>
              <p className={styles.statDetail}>
                Every reservation of this room’s seats, with their students.
              </p>
              <p>
                <Link to={roomReservationsPath(room.id)}>All of this room’s reservations</Link>
              </p>
              <p>
                <Link to={blockingReservationsPath({ roomId: room.id })}>Those still in effect</Link>
              </p>
            </div>
          </Card>
        </aside>
      </div>
    </>
  );
}
