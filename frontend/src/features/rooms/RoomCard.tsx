import { Link } from 'react-router';
import type { RoomSummary } from '../../api/types';
import { Icon } from '../../components/ui/Icon';
import { Badge } from '../../components/ui/layout';
import { formatPlainTime } from '../../time/format';
import { parseLocalTime } from '../../time/libraryTime';
import { AMENITY_LABELS, floorLabel, ROOM_TYPE_LABELS, seatCountLabel } from './labels';
import styles from './RoomCard.module.css';

export function RoomCard({ room }: { readonly room: RoomSummary }) {
  const opens = formatPlainTime(parseLocalTime(room.openingHours.opensAt));
  const closes = formatPlainTime(parseLocalTime(room.openingHours.closesAt));
  return (
    <article className={styles.card}>
      <div className={styles.top}>
        <Badge tone="navy">{ROOM_TYPE_LABELS[room.roomType]}</Badge>
        <span className={styles.code}>{room.code}</span>
      </div>
      <h3 className={styles.name}>
        <Link to={`/rooms/${String(room.id)}`} className={styles.link}>
          {room.name}
        </Link>
      </h3>
      <dl className={styles.facts}>
        <div>
          <dt>
            <Icon name="floor" size={16} />
            <span className="visually-hidden">Floor</span>
          </dt>
          <dd>{floorLabel(room.floor)}</dd>
        </div>
        <div>
          <dt>
            <Icon name="seat" size={16} />
            <span className="visually-hidden">Capacity</span>
          </dt>
          <dd>{seatCountLabel(room.activeSeats)}</dd>
        </div>
        <div>
          <dt>
            <Icon name="clock" size={16} />
            <span className="visually-hidden">Opening hours</span>
          </dt>
          <dd>
            {opens} – {closes}
          </dd>
        </div>
      </dl>
      {room.amenities.length > 0 ? (
        <ul className={styles.amenities} aria-label="Amenities">
          {room.amenities.map((amenity) => (
            <li key={amenity}>{AMENITY_LABELS[amenity]}</li>
          ))}
        </ul>
      ) : (
        <p className={styles.noAmenities}>No listed amenities</p>
      )}
      <span className={styles.cta} aria-hidden="true">
        View seats <Icon name="arrowRight" size={16} />
      </span>
    </article>
  );
}
