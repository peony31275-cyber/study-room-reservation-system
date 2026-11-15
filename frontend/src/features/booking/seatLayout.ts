export interface SeatRow<T> {
  readonly key: string;
  /** "Row A", or null for seats whose labels don't name rows. */
  readonly name: string | null;
  readonly seats: readonly T[];
}

const LETTER_AND_NUMBER = /^([A-Za-z]+)\s*-?\s*(\d+)$/;
const PLAIN_ROW_LENGTH = 10;

/**
 * Rows for a room's seat map, from its seats' own labels: "A1" to "A5" make row A, and rows come in
 * letter order (A, B, ..., Z, AA). Nothing assumes a room's layout: when not every label is a letter and a
 * number, the seats go in plain rows of ten, in the order the API gave them (natural label order).
 */
export function seatRows<T extends { readonly label: string }>(seats: readonly T[]): SeatRow<T>[] {
  const parsed = seats.map((seat) => {
    const match = LETTER_AND_NUMBER.exec(seat.label.trim());
    return match?.[1] !== undefined && match[2] !== undefined
      ? { seat, row: match[1].toUpperCase(), number: Number(match[2]) }
      : null;
  });
  const named = parsed.filter((item) => item !== null);
  if (seats.length > 0 && named.length === seats.length) {
    const rows = new Map<string, { seat: T; number: number }[]>();
    for (const item of named) {
      const row = rows.get(item.row) ?? [];
      row.push(item);
      rows.set(item.row, row);
    }
    return [...rows.entries()]
      .sort(([a], [b]) => a.length - b.length || a.localeCompare(b))
      .map(([row, items]) => ({
        key: row,
        name: `Row ${row}`,
        seats: items.sort((x, y) => x.number - y.number).map((item) => item.seat),
      }));
  }
  const rows: SeatRow<T>[] = [];
  for (let index = 0; index < seats.length; index += PLAIN_ROW_LENGTH) {
    rows.push({ key: String(index), name: null, seats: seats.slice(index, index + PLAIN_ROW_LENGTH) });
  }
  return rows;
}
