import { describe, expect, it } from 'vitest';
import { seatRows } from './seatLayout';

const seats = (...labels: string[]) => labels.map((label) => ({ label }));
const labels = (rows: ReturnType<typeof seatRows<{ label: string }>>) =>
  rows.map((row) => [row.name, row.seats.map((seat) => seat.label).join(' ')]);

describe('seat rows', () => {
  it('makes a row of each letter, seats in number order (A2 before A10)', () => {
    expect(labels(seatRows(seats('A1', 'A10', 'A2', 'B1', 'B2')))).toEqual([
      ['Row A', 'A1 A2 A10'],
      ['Row B', 'B1 B2'],
    ]);
  });

  it('orders rows A to Z, then AA', () => {
    expect(seatRows(seats('AA1', 'B1', 'A1')).map((row) => row.key)).toEqual(['A', 'B', 'AA']);
  });

  it('puts labels that don’t name rows in plain rows of ten, in the API’s order', () => {
    const odd = seats(...Array.from({ length: 12 }, (_, index) => `Desk ${String(index + 1)} (east)`));
    const rows = seatRows(odd);
    expect(rows.map((row) => [row.name, row.seats.length])).toEqual([
      [null, 10],
      [null, 2],
    ]);
  });

  it('has no rows for no seats', () => {
    expect(seatRows([])).toEqual([]);
  });
});
