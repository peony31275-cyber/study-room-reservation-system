import type { Seat } from '../../api/types';
import { Icon } from '../../components/ui/Icon';
import styles from './booking.module.css';
import { seatRows } from './seatLayout';

interface SeatGridProps {
  readonly seats: readonly Seat[];
  /** The ids of the seats free for the chosen time; null while that isn't known. */
  readonly available: ReadonlySet<number> | null;
  readonly selectedId: number | null;
  readonly onSelect: (seat: Seat) => void;
}

function features(seat: Seat): string {
  return [seat.hasPowerOutlet ? 'power outlet' : '', seat.nearWindow ? 'by a window' : '']
    .filter((text) => text !== '')
    .join(', ');
}

/**
 * The room's active seats as a map, row by row. Free seats are buttons that can be chosen (aria-pressed);
 * taken ones are disabled; every state is in words too, not only in colour.
 */
export function SeatGrid({ seats, available, selectedId, onSelect }: SeatGridProps) {
  const rows = seatRows(seats);
  return (
    <div className={styles.seatMap}>
      <ul className={styles.legend} aria-label="Legend">
        <li>
          <span className={`${styles.swatch} ${styles.swatchFree}`} aria-hidden="true" /> Free
        </li>
        <li>
          <span className={`${styles.swatch} ${styles.swatchTaken}`} aria-hidden="true" /> Taken
        </li>
        <li>
          <span className={`${styles.swatch} ${styles.swatchSelected}`} aria-hidden="true" /> Your choice
        </li>
        <li>
          <Icon name="power" size={14} /> Power outlet
        </li>
        <li>
          <Icon name="window" size={14} /> By a window
        </li>
      </ul>
      <div className={styles.rows}>
        {rows.map((row) => (
          <div
            key={row.key}
            className={styles.row}
            role="group"
            aria-label={
              row.name ??
              `Seats ${row.seats[0]?.label ?? ''} to ${row.seats[row.seats.length - 1]?.label ?? ''}`
            }
          >
            {row.name !== null && (
              <span className={styles.rowName} aria-hidden="true">
                {row.name.replace('Row ', '')}
              </span>
            )}
            <div className={styles.rowSeats}>
              {row.seats.map((seat) => {
                const free = available?.has(seat.id) === true;
                const selected = seat.id === selectedId;
                const state = available === null ? 'availability unknown' : free ? 'free' : 'taken';
                const extra = features(seat);
                return (
                  <button
                    key={seat.id}
                    type="button"
                    className={[
                      styles.seat,
                      available === null ? styles.seatUnknown : free ? styles.seatFree : styles.seatTaken,
                      selected ? styles.seatSelected : '',
                    ].join(' ')}
                    aria-pressed={selected}
                    disabled={!free}
                    onClick={() => {
                      onSelect(seat);
                    }}
                  >
                    <span className={styles.seatLabel}>{seat.label}</span>
                    <span className={styles.seatIcons} aria-hidden="true">
                      {seat.hasPowerOutlet && <Icon name="power" size={12} />}
                      {seat.nearWindow && <Icon name="window" size={12} />}
                    </span>
                    <span className="visually-hidden">
                      , {state}
                      {extra === '' ? '' : `, ${extra}`}
                    </span>
                  </button>
                );
              })}
            </div>
          </div>
        ))}
      </div>
    </div>
  );
}
