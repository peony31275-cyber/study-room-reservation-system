import { http, HttpResponse, type JsonBodyType } from 'msw';
import type {
  Amenity,
  Reservation,
  ReservationStatus,
  RoomDetails,
  RoomType,
  Seat,
  UserAccount,
} from '../api/types';

/**
 * An in-memory stand-in for the Spring Boot API, for component tests: the same paths, parameters and
 * problem bodies (RFC 9457 with `code`), checked bearer tokens, and just enough of the rules (seat
 * overlaps, status changes) for the app's flows. It's a test double, not a second backend: business rules
 * stay the server's, and the tests that need a specific refusal set it up with server.use(...).
 */

export const BASE = '/api/v1';

export const STUDENT: UserAccount = {
  id: 7,
  email: 'alex.morgan@example.test',
  fullName: 'Alex Morgan',
  role: 'STUDENT',
};
export const STUDENT_PASSWORD = 'correct horse battery';
export const STUDENT_TOKEN = 'test-token-for-student-7';

interface RoomRecord extends RoomDetails {
  readonly seats: readonly Seat[];
}

function seatsFor(roomId: number, labels: readonly string[], windowLabels: readonly string[] = []): Seat[] {
  return labels.map((label, index) => ({
    id: roomId * 100 + index + 1,
    label,
    hasPowerOutlet: index % 2 === 0,
    nearWindow: windowLabels.includes(label),
    active: true,
  }));
}

function room(
  id: number,
  code: string,
  name: string,
  floor: number,
  roomType: RoomType,
  amenities: Amenity[],
  labels: string[],
  description: string | null = null,
): RoomRecord {
  const seats = seatsFor(id, labels, ['A1', 'B1']);
  return {
    id,
    code,
    name,
    floor,
    roomType,
    description,
    openingHours: { opensAt: '08:00:00', closesAt: '22:00:00' },
    amenities,
    totalSeats: seats.length,
    activeSeats: seats.length,
    seats,
  };
}

export const ROOMS: readonly RoomRecord[] = [
  room(
    1,
    'Q01',
    'Quiet Study 1',
    1,
    'QUIET',
    ['WHITEBOARD'],
    ['A1', 'A2', 'A3', 'A10', 'B1', 'B2'],
    'Silent study.',
  ),
  room(2, 'G01', 'Group Room Atrium', 2, 'GROUP', ['PROJECTOR', 'WHITEBOARD'], ['A1', 'A2', 'A3', 'A4']),
  room(3, 'C01', 'Computer Lab', 3, 'COMPUTER', ['MONITOR'], ['A1', 'A2']),
];

interface State {
  reservations: Reservation[];
  nextReservationId: number;
  accounts: { account: UserAccount; password: string }[];
}

let state: State = initialState();

function initialState(): State {
  return {
    reservations: [],
    nextReservationId: 100,
    accounts: [{ account: STUDENT, password: STUDENT_PASSWORD }],
  };
}

/** Every request the fake received, for assertions on what the app sent. */
export const requests: { method: string; url: URL; body: unknown }[] = [];

export function resetFakeApi(): void {
  state = initialState();
  requests.length = 0;
}

export function addReservation(
  overrides: Partial<Reservation> & Pick<Reservation, 'startTime' | 'endTime'>,
): Reservation {
  const target = ROOMS[0];
  const seat = target?.seats[0];
  if (target === undefined || seat === undefined) {
    throw new Error('No room fixture');
  }
  const reservation: Reservation = {
    id: state.nextReservationId++,
    status: 'CONFIRMED',
    room: { id: target.id, code: target.code, name: target.name, floor: target.floor },
    seat: { id: seat.id, label: seat.label },
    createdAt: '2026-11-15T18:00:00Z',
    checkedInAt: null,
    cancelledAt: null,
    cancelledBy: null,
    cancellationReason: null,
    version: 0,
    ...overrides,
  };
  state.reservations.push(reservation);
  return reservation;
}

export function reservationsInFake(): readonly Reservation[] {
  return state.reservations;
}

/** A change made elsewhere (another tab, the library, the scheduled job) while a page shows the old copy. */
export function changeReservation(id: number, changes: Partial<Reservation>): Reservation {
  const index = state.reservations.findIndex((item) => item.id === id);
  const found = state.reservations[index];
  if (found === undefined) {
    throw new Error(`No reservation ${String(id)}`);
  }
  const changed: Reservation = { ...found, ...changes, version: found.version + 1 };
  state.reservations[index] = changed;
  return changed;
}

export function problem(status: number, code: string, detail: string, extra: Record<string, unknown> = {}) {
  return HttpResponse.json(
    {
      type: 'about:blank',
      title: code,
      status,
      detail,
      code,
      timestamp: '2026-11-16T17:00:00.000Z',
      ...extra,
    },
    { status, headers: { 'Content-Type': 'application/problem+json' } },
  );
}

function authorized(request: Request): boolean {
  return request.headers.get('Authorization') === `Bearer ${STUDENT_TOKEN}`;
}

function page<T extends JsonBodyType>(items: readonly T[], url: URL) {
  const number = Number(url.searchParams.get('page') ?? '0');
  const size = Number(url.searchParams.get('size') ?? '10');
  return {
    content: items.slice(number * size, number * size + size),
    page: number,
    size,
    totalElements: items.length,
    totalPages: Math.ceil(items.length / size),
  };
}

const ACTIVE: readonly ReservationStatus[] = ['CONFIRMED', 'CHECKED_IN'];

function overlaps(reservation: Reservation, start: number, end: number): boolean {
  return (
    ACTIVE.includes(reservation.status) &&
    Date.parse(reservation.startTime) < end &&
    start < Date.parse(reservation.endTime)
  );
}

async function record(request: Request): Promise<void> {
  let body: unknown = undefined;
  if (request.method !== 'GET' && request.method !== 'DELETE') {
    const text = await request.clone().text();
    body = text === '' ? undefined : JSON.parse(text);
  }
  requests.push({ method: request.method, url: new URL(request.url), body });
}

function unauthorized() {
  return problem(401, 'INVALID_ACCESS_TOKEN', 'The access token is invalid or has expired.');
}

function summaryOf(record: RoomRecord) {
  return {
    id: record.id,
    code: record.code,
    name: record.name,
    floor: record.floor,
    roomType: record.roomType,
    openingHours: record.openingHours,
    amenities: record.amenities,
    activeSeats: record.activeSeats,
  };
}

function detailsOf(record: RoomRecord): RoomDetails {
  const { seats: _seats, ...details } = record;
  return details;
}

export const handlers = [
  http.all(`${BASE}/*`, async ({ request }) => {
    await record(request);
    return undefined;
  }),

  http.post(`${BASE}/auth/login`, async ({ request }) => {
    const body = (await request.json()) as { email?: string; password?: string };
    const found = state.accounts.find(
      (item) => item.account.email === body.email?.trim().toLowerCase() && item.password === body.password,
    );
    if (found === undefined) {
      return problem(401, 'INVALID_CREDENTIALS', 'The email or password is incorrect.');
    }
    return HttpResponse.json(
      { accessToken: STUDENT_TOKEN, tokenType: 'Bearer', expiresIn: 3600 },
      { headers: { 'Cache-Control': 'no-store' } },
    );
  }),

  http.post(`${BASE}/auth/register`, async ({ request }) => {
    const body = (await request.json()) as { email: string; password: string; fullName: string };
    const email = body.email.trim().toLowerCase();
    if (state.accounts.some((item) => item.account.email === email)) {
      return problem(409, 'DUPLICATE_EMAIL', 'An account with this email already exists.');
    }
    const account: UserAccount = { id: 7, email, fullName: body.fullName, role: 'STUDENT' };
    state.accounts = [{ account, password: body.password }];
    return HttpResponse.json(account, { status: 201 });
  }),

  http.get(`${BASE}/users/me`, ({ request }) => {
    if (!authorized(request)) {
      return unauthorized();
    }
    return HttpResponse.json(state.accounts[0]?.account ?? STUDENT);
  }),

  http.get(`${BASE}/rooms`, ({ request }) => {
    if (!authorized(request)) {
      return unauthorized();
    }
    const url = new URL(request.url);
    const floor = url.searchParams.get('floor');
    const type = url.searchParams.get('type');
    const amenities = url.searchParams.getAll('amenity');
    const minSeats = url.searchParams.get('minSeats');
    const [field = 'code', direction = 'asc'] = (url.searchParams.get('sort') ?? 'code,asc').split(',');
    const matching = ROOMS.filter(
      (item) =>
        (floor === null || item.floor === Number(floor)) &&
        (type === null || item.roomType === type) &&
        amenities.every((amenity) => (item.amenities as string[]).includes(amenity)) &&
        (minSeats === null || item.activeSeats >= Number(minSeats)),
    )
      .map(summaryOf)
      .sort((a, b) => {
        const key = field === 'type' ? 'roomType' : (field as 'code' | 'name' | 'floor');
        const order = String(a[key]).localeCompare(String(b[key]), 'en', { numeric: true });
        return direction === 'desc' ? -order : order;
      });
    return HttpResponse.json(page(matching, url));
  }),

  http.get(`${BASE}/rooms/:id`, ({ request, params }) => {
    if (!authorized(request)) {
      return unauthorized();
    }
    const found = ROOMS.find((item) => item.id === Number(params.id));
    return found === undefined
      ? problem(404, 'RESOURCE_NOT_FOUND', 'Room not found.')
      : HttpResponse.json(detailsOf(found));
  }),

  http.get(`${BASE}/rooms/:id/seats`, ({ request, params }) => {
    if (!authorized(request)) {
      return unauthorized();
    }
    const found = ROOMS.find((item) => item.id === Number(params.id));
    return found === undefined
      ? problem(404, 'RESOURCE_NOT_FOUND', 'Room not found.')
      : HttpResponse.json(found.seats);
  }),

  http.get(`${BASE}/rooms/:id/availability`, ({ request, params }) => {
    if (!authorized(request)) {
      return unauthorized();
    }
    const found = ROOMS.find((item) => item.id === Number(params.id));
    if (found === undefined) {
      return problem(404, 'RESOURCE_NOT_FOUND', 'Room not found.');
    }
    const url = new URL(request.url);
    const startText = url.searchParams.get('startTime');
    const endText = url.searchParams.get('endTime');
    if (startText === null || endText === null) {
      return problem(400, 'INVALID_PARAMETER', 'startTime and endTime are required.');
    }
    const start = Date.parse(startText);
    const end = Date.parse(endText);
    const taken = new Set(
      state.reservations.filter((item) => overlaps(item, start, end)).map((item) => item.seat.id),
    );
    return HttpResponse.json({
      roomId: found.id,
      roomCode: found.code,
      roomName: found.name,
      startTime: new Date(start).toISOString().replace('.000Z', 'Z'),
      endTime: new Date(end).toISOString().replace('.000Z', 'Z'),
      activeSeats: found.seats.length,
      availableSeats: found.seats
        .filter((seat) => !taken.has(seat.id))
        .map(({ id, label, hasPowerOutlet, nearWindow }) => ({ id, label, hasPowerOutlet, nearWindow })),
    });
  }),

  http.get(`${BASE}/reservations/my`, ({ request }) => {
    if (!authorized(request)) {
      return unauthorized();
    }
    const url = new URL(request.url);
    const statuses = url.searchParams.getAll('status');
    const from = url.searchParams.get('from');
    const to = url.searchParams.get('to');
    const [field = 'startTime', direction = 'desc'] = (
      url.searchParams.get('sort') ?? 'startTime,desc'
    ).split(',');
    const matching = state.reservations
      .filter(
        (item) =>
          (statuses.length === 0 || statuses.includes(item.status)) &&
          (from === null || Date.parse(item.endTime) > Date.parse(from)) &&
          (to === null || Date.parse(item.startTime) < Date.parse(to)),
      )
      .sort((a, b) => {
        const key = field === 'createdAt' ? 'createdAt' : 'startTime';
        const order = Date.parse(a[key]) - Date.parse(b[key]) || a.id - b.id;
        return direction === 'asc' ? order : -order;
      });
    return HttpResponse.json(page(matching, url));
  }),

  http.get(`${BASE}/reservations/:id`, ({ request, params }) => {
    if (!authorized(request)) {
      return unauthorized();
    }
    const found = state.reservations.find((item) => item.id === Number(params.id));
    return found === undefined
      ? problem(404, 'RESOURCE_NOT_FOUND', 'Reservation not found.')
      : HttpResponse.json(found);
  }),

  http.post(`${BASE}/reservations`, async ({ request }) => {
    if (!authorized(request)) {
      return unauthorized();
    }
    const body = (await request.json()) as { seatId: number; startTime: string; endTime: string };
    const target = ROOMS.find((item) => item.seats.some((seat) => seat.id === body.seatId));
    const seat = target?.seats.find((item) => item.id === body.seatId);
    if (target === undefined || seat === undefined) {
      return problem(404, 'RESOURCE_NOT_FOUND', 'Seat not found.');
    }
    const start = Date.parse(body.startTime);
    const end = Date.parse(body.endTime);
    if (state.reservations.some((item) => item.seat.id === seat.id && overlaps(item, start, end))) {
      return problem(409, 'SEAT_ALREADY_RESERVED', 'The seat is already reserved for part of this time.');
    }
    const reservation = addReservation({
      startTime: new Date(start).toISOString().replace('.000Z', 'Z'),
      endTime: new Date(end).toISOString().replace('.000Z', 'Z'),
      room: { id: target.id, code: target.code, name: target.name, floor: target.floor },
      seat: { id: seat.id, label: seat.label },
      createdAt: '2026-11-16T17:00:00Z',
    });
    return HttpResponse.json(reservation, {
      status: 201,
      headers: { Location: `http://localhost:3000${BASE}/reservations/${String(reservation.id)}` },
    });
  }),

  http.delete(`${BASE}/reservations/:id`, ({ request, params }) => {
    if (!authorized(request)) {
      return unauthorized();
    }
    const index = state.reservations.findIndex((item) => item.id === Number(params.id));
    const found = state.reservations[index];
    if (found === undefined) {
      return problem(404, 'RESOURCE_NOT_FOUND', 'Reservation not found.');
    }
    if (found.status !== 'CONFIRMED') {
      return problem(409, 'RESERVATION_NOT_CANCELLABLE', 'Only a confirmed reservation can be cancelled.');
    }
    const cancelled: Reservation = {
      ...found,
      status: 'CANCELLED',
      cancelledAt: '2026-11-16T17:00:00Z',
      cancelledBy: 'OWNER',
      version: found.version + 1,
    };
    state.reservations[index] = cancelled;
    return HttpResponse.json(cancelled);
  }),

  http.post(`${BASE}/reservations/:id/check-in`, ({ request, params }) => {
    if (!authorized(request)) {
      return unauthorized();
    }
    const index = state.reservations.findIndex((item) => item.id === Number(params.id));
    const found = state.reservations[index];
    if (found === undefined) {
      return problem(404, 'RESOURCE_NOT_FOUND', 'Reservation not found.');
    }
    if (found.status !== 'CONFIRMED') {
      return problem(409, 'INVALID_STATUS_TRANSITION', 'Only a confirmed reservation can be checked in to.');
    }
    const checkedIn: Reservation = {
      ...found,
      status: 'CHECKED_IN',
      checkedInAt: '2026-11-16T17:00:00Z',
      version: found.version + 1,
    };
    state.reservations[index] = checkedIn;
    return HttpResponse.json(checkedIn);
  }),
];
