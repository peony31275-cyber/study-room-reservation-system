/**
 * The reservations that block deactivating a room or retiring a seat: confirmed or checked in, and not
 * ended, as GET /api/v1/admin/reservations documents for exactly this question.
 */
export function blockingReservationsPath(target: {
  readonly roomId: number;
  readonly seatId?: number;
}): string {
  const params = new URLSearchParams();
  params.append('status', 'CONFIRMED');
  params.append('status', 'CHECKED_IN');
  params.set('roomId', String(target.roomId));
  if (target.seatId !== undefined) {
    params.set('seatId', String(target.seatId));
  }
  params.set('when', 'upcoming');
  return `/admin/reservations?${params.toString()}`;
}

/** Every reservation of a room's seats. */
export function roomReservationsPath(roomId: number): string {
  return `/admin/reservations?roomId=${String(roomId)}`;
}
