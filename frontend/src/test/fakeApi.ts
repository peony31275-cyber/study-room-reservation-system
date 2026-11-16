import { http, HttpResponse, type JsonBodyType } from 'msw';
import type { AdminReservation, AdminRoomDetails, AdminRoomSummary, AdminSeat } from '../api/admin';
import type {
  Amenity,
  OpeningHours,
  Reservation,
  ReservationStatus,
  Role,
  RoomDetails,
  RoomSummary,
  RoomType,
  Seat,
  UserAccount,
} from '../api/types';

/**
 * An in-memory stand-in for the Spring Boot API, for component tests: the same paths, parameters and
 * problem bodies (RFC 9457 with `code`), bearer tokens looked up to their accounts and roles on every
 * request (as the backend reads them from the database), and just enough of the rules (seat overlaps,
 * status changes, versions, duplicate codes and labels) for the app's flows. It's a test double, not a
 * second backend: a test that needs a specific refusal sets it up with server.use(...).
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

export const ADMIN: UserAccount = {
  id: 1,
  email: 'casey.admin@example.test',
  fullName: 'Casey Admin',
  role: 'ADMIN',
};
export const ADMIN_PASSWORD = 'admin passphrase for tests';
export const ADMIN_TOKEN = 'test-token-for-admin-1';

/** Another student, who owns reservations in the administrators' tests. */
export const OTHER_STUDENT: UserAccount = {
  id: 9,
  email: 'jordan.lee@example.test',
  fullName: 'Jordan Lee',
  role: 'STUDENT',
};

interface SeatRecord extends Seat {
  readonly roomId: number;
  readonly version: number;
}

interface RoomRecord {
  readonly id: number;
  readonly code: string;
  readonly name: string;
  readonly floor: number;
  readonly roomType: RoomType;
  readonly description: string | null;
  readonly openingHours: OpeningHours;
  readonly amenities: readonly Amenity[];
  readonly active: boolean;
  readonly version: number;
  readonly createdAt: string;
  readonly updatedAt: string;
  readonly seats: readonly SeatRecord[];
}

interface ReservationRecord extends Reservation {
  readonly userId: number;
  readonly cancelledByUserId: number | null;
  readonly updatedAt: string;
}

function seatsFor(
  roomId: number,
  labels: readonly string[],
  windowLabels: readonly string[] = [],
): SeatRecord[] {
  return labels.map((label, index) => ({
    id: roomId * 100 + index + 1,
    roomId,
    label,
    hasPowerOutlet: index % 2 === 0,
    nearWindow: windowLabels.includes(label),
    active: true,
    version: 0,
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
  return {
    id,
    code,
    name,
    floor,
    roomType,
    description,
    openingHours: { opensAt: '08:00:00', closesAt: '22:00:00' },
    amenities,
    active: true,
    version: 0,
    createdAt: '2026-11-01T16:00:00Z',
    updatedAt: '2026-11-01T16:00:00Z',
    seats: seatsFor(id, labels, ['A1', 'B1']),
  };
}

/** The rooms every test starts with: all active, every seat in service. */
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

interface AccountRecord {
  readonly account: UserAccount;
  readonly password: string;
  readonly token: string;
}

interface State {
  rooms: RoomRecord[];
  reservations: ReservationRecord[];
  accounts: AccountRecord[];
  nextReservationId: number;
  nextRoomId: number;
  nextSeatId: number;
  nextAccountId: number;
}

let state: State = initialState();

function initialState(): State {
  return {
    rooms: structuredClone(ROOMS) as RoomRecord[],
    reservations: [],
    accounts: [
      { account: STUDENT, password: STUDENT_PASSWORD, token: STUDENT_TOKEN },
      { account: ADMIN, password: ADMIN_PASSWORD, token: ADMIN_TOKEN },
      { account: OTHER_STUDENT, password: 'not used in tests', token: 'test-token-for-student-9' },
    ],
    nextReservationId: 100,
    nextRoomId: 50,
    nextSeatId: 5000,
    nextAccountId: 100,
  };
}

/** Every request the fake received, for assertions on what the app sent. */
export const requests: { method: string; url: URL; body: unknown }[] = [];

export function resetFakeApi(): void {
  state = initialState();
  requests.length = 0;
}

function now(): string {
  return new Date().toISOString().replace('.000Z', 'Z');
}

type ReservationOverrides = Partial<Omit<ReservationRecord, 'room' | 'seat'>> &
  Pick<Reservation, 'startTime' | 'endTime'> & { room?: Reservation['room']; seat?: Reservation['seat'] };

/** A reservation in the fake's database: by default the student's, of Quiet Study 1's seat A1, CONFIRMED. */
export function addReservation(overrides: ReservationOverrides): Reservation {
  const target = state.rooms[0];
  const seat = target?.seats[0];
  if (target === undefined || seat === undefined) {
    throw new Error('No room fixture');
  }
  const userId = overrides.userId ?? STUDENT.id;
  const createdAt = overrides.createdAt ?? '2026-11-15T18:00:00Z';
  const cancelledBy = overrides.cancelledBy ?? null;
  const record: ReservationRecord = {
    id: state.nextReservationId++,
    status: 'CONFIRMED',
    room: { id: target.id, code: target.code, name: target.name, floor: target.floor },
    seat: { id: seat.id, label: seat.label },
    createdAt,
    checkedInAt: null,
    cancelledAt: null,
    cancelledBy,
    cancellationReason: null,
    version: 0,
    userId,
    cancelledByUserId: cancelledBy === null ? null : cancelledBy === 'OWNER' ? userId : ADMIN.id,
    updatedAt: createdAt,
    ...overrides,
  };
  state.reservations.push(record);
  return toStudentReservation(record);
}

/** The fake's reservations, as their owners see them. */
export function reservationsInFake(): readonly Reservation[] {
  return state.reservations.map(toStudentReservation);
}

/** A change made elsewhere (another tab, the library, the scheduled job) while a page shows the old copy. */
export function changeReservation(id: number, changes: Partial<ReservationRecord>): Reservation {
  const index = state.reservations.findIndex((item) => item.id === id);
  const found = state.reservations[index];
  if (found === undefined) {
    throw new Error(`No reservation ${String(id)}`);
  }
  const cancelledBy = changes.cancelledBy ?? found.cancelledBy;
  const changed: ReservationRecord = {
    ...found,
    ...changes,
    cancelledByUserId:
      changes.cancelledByUserId ??
      (cancelledBy === null ? null : cancelledBy === 'OWNER' ? found.userId : ADMIN.id),
    version: found.version + 1,
    updatedAt: now(),
  };
  state.reservations[index] = changed;
  return toStudentReservation(changed);
}

/** A change to a room made elsewhere (another administrator) while a page shows the old copy. */
export function changeRoomElsewhere(id: number, changes: Partial<Omit<RoomRecord, 'id' | 'seats'>>): void {
  const found = state.rooms.find((item) => item.id === id);
  if (found === undefined) {
    throw new Error(`No room ${String(id)}`);
  }
  replaceRoom({ ...found, ...changes, version: found.version + 1, updatedAt: now() });
}

/** A change to a seat made elsewhere while a page shows the old copy. */
export function changeSeatElsewhere(id: number, changes: Partial<Omit<SeatRecord, 'id' | 'roomId'>>): void {
  const found = findSeat(id);
  if (found === undefined) {
    throw new Error(`No seat ${String(id)}`);
  }
  replaceSeat({ ...found.seat, ...changes, version: found.seat.version + 1 });
}

/** The role the server now gives an account: a demotion takes effect on its next request, as in the backend. */
export function setRole(accountId: number, role: Role): void {
  state.accounts = state.accounts.map((item) =>
    item.account.id === accountId ? { ...item, account: { ...item.account, role } } : item,
  );
}

/** The fake's rooms now, as administrators see them. */
export function roomsInFake(): readonly AdminRoomDetails[] {
  return state.rooms.map(adminDetailsOf);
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

function accountOf(request: Request): UserAccount | null {
  const header = request.headers.get('Authorization');
  return state.accounts.find((item) => header === `Bearer ${item.token}`)?.account ?? null;
}

function unauthorized() {
  return problem(401, 'INVALID_ACCESS_TOKEN', 'The access token is invalid or has expired.');
}

function forbidden() {
  return problem(403, 'ACCESS_DENIED', 'Access is denied.');
}

/** The caller, if they're an administrator now; else the refusal to send (401 or 403). */
function administrator(request: Request): UserAccount | Response {
  const account = accountOf(request);
  if (account === null) {
    return unauthorized();
  }
  return account.role === 'ADMIN' ? account : forbidden();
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

/** Confirmed or checked in, and not ended: what blocks a deactivation. */
function stillActive(reservation: Reservation): boolean {
  return ACTIVE.includes(reservation.status) && Date.parse(reservation.endTime) > Date.now();
}

async function record(request: Request): Promise<void> {
  // A request its page abandoned (unmounted at the end of a test) isn't the next test's.
  if (request.signal.aborted) {
    return;
  }
  let body: unknown = undefined;
  if (request.method !== 'GET' && request.method !== 'DELETE') {
    const text = await request.clone().text();
    body = text === '' ? undefined : JSON.parse(text);
  }
  requests.push({ method: request.method, url: new URL(request.url), body });
}

function activeSeatsOf(item: RoomRecord): readonly SeatRecord[] {
  return item.seats.filter((seat) => seat.active);
}

function studentSeat({ id, label, hasPowerOutlet, nearWindow, active }: SeatRecord): Seat {
  return { id, label, hasPowerOutlet, nearWindow, active };
}

function summaryOf(item: RoomRecord): RoomSummary {
  return {
    id: item.id,
    code: item.code,
    name: item.name,
    floor: item.floor,
    roomType: item.roomType,
    openingHours: item.openingHours,
    amenities: item.amenities,
    activeSeats: activeSeatsOf(item).length,
  };
}

function detailsOf(item: RoomRecord): RoomDetails {
  const seats = activeSeatsOf(item).length;
  return { ...summaryOf(item), description: item.description, totalSeats: seats, activeSeats: seats };
}

function adminSeatOf({
  id,
  roomId,
  label,
  hasPowerOutlet,
  nearWindow,
  active,
  version,
}: SeatRecord): AdminSeat {
  return { id, roomId, label, hasPowerOutlet, nearWindow, active, version };
}

function adminSummaryOf(item: RoomRecord): AdminRoomSummary {
  return {
    id: item.id,
    code: item.code,
    name: item.name,
    floor: item.floor,
    roomType: item.roomType,
    openingHours: item.openingHours,
    amenities: item.amenities,
    active: item.active,
    totalSeats: item.seats.length,
    activeSeats: activeSeatsOf(item).length,
    version: item.version,
    updatedAt: item.updatedAt,
  };
}

const NATURAL = new Intl.Collator('en', { numeric: true });

function adminDetailsOf(item: RoomRecord): AdminRoomDetails {
  return {
    ...adminSummaryOf(item),
    description: item.description,
    seats: [...item.seats].sort((a, b) => NATURAL.compare(a.label, b.label)).map(adminSeatOf),
    createdAt: item.createdAt,
  };
}

function toStudentReservation(item: ReservationRecord): Reservation {
  const {
    userId: _userId,
    cancelledByUserId: _cancelledByUserId,
    updatedAt: _updatedAt,
    ...reservation
  } = item;
  return reservation;
}

function toAdminReservation(item: ReservationRecord): AdminReservation {
  const owner = state.accounts.find((entry) => entry.account.id === item.userId)?.account;
  return {
    id: item.id,
    status: item.status,
    startTime: item.startTime,
    endTime: item.endTime,
    room: item.room,
    seat: item.seat,
    owner: { id: item.userId, fullName: owner?.fullName ?? null, email: owner?.email ?? null },
    createdAt: item.createdAt,
    updatedAt: item.updatedAt,
    checkedInAt: item.checkedInAt,
    cancelledAt: item.cancelledAt,
    cancelledByUserId: item.cancelledByUserId,
    cancellationReason: item.cancellationReason,
    version: item.version,
  };
}

function findRoom(id: unknown): RoomRecord | undefined {
  return state.rooms.find((item) => item.id === Number(id));
}

function replaceRoom(next: RoomRecord): void {
  state.rooms = state.rooms.map((item) => (item.id === next.id ? next : item));
}

function findSeat(id: unknown): { room: RoomRecord; seat: SeatRecord } | undefined {
  for (const item of state.rooms) {
    const seat = item.seats.find((candidate) => candidate.id === Number(id));
    if (seat !== undefined) {
      return { room: item, seat };
    }
  }
  return undefined;
}

function replaceSeat(next: SeatRecord): void {
  const owner = findRoom(next.roomId);
  if (owner !== undefined) {
    replaceRoom({ ...owner, seats: owner.seats.map((seat) => (seat.id === next.id ? next : seat)) });
  }
}

function staleVersion(kind: 'Room' | 'Seat', id: number, current: number, expected: unknown) {
  return problem(
    409,
    'OPTIMISTIC_LOCK_CONFLICT',
    `${kind} ${String(id)} is at version ${String(current)}, not ${String(expected)}: it was changed in the meantime. Reload it and apply the change again.`,
  );
}

function unknownMembers(body: Record<string, unknown>, allowed: readonly string[]): boolean {
  return Object.keys(body).some((key) => !allowed.includes(key));
}

function malformed() {
  return problem(400, 'MALFORMED_REQUEST', 'The request body is malformed.');
}

const ROOM_SORT_KEYS: Record<string, 'code' | 'name' | 'floor' | 'roomType'> = {
  code: 'code',
  name: 'name',
  floor: 'floor',
  type: 'roomType',
};

function sortRooms<T extends RoomSummary | AdminRoomSummary>(items: T[], sortParam: string | null): T[] {
  const [field = 'code', direction = 'asc'] = (sortParam ?? 'code,asc').split(',');
  const key = ROOM_SORT_KEYS[field] ?? 'code';
  return items.sort((a, b) => {
    const order = String(a[key]).localeCompare(String(b[key]), 'en', { numeric: true });
    return direction === 'desc' ? -order : order;
  });
}

function roomMatches(item: RoomRecord, url: URL): boolean {
  const floor = url.searchParams.get('floor');
  const type = url.searchParams.get('type');
  const amenities = url.searchParams.getAll('amenity');
  const minSeats = url.searchParams.get('minSeats');
  return (
    (floor === null || item.floor === Number(floor)) &&
    (type === null || item.roomType === type) &&
    amenities.every((amenity) => (item.amenities as string[]).includes(amenity)) &&
    (minSeats === null || activeSeatsOf(item).length >= Number(minSeats))
  );
}

function sortReservations(items: ReservationRecord[], sortParam: string | null): ReservationRecord[] {
  const [field = 'startTime', direction = 'desc'] = (sortParam ?? 'startTime,desc').split(',');
  return items.sort((a, b) => {
    const key = field === 'createdAt' ? 'createdAt' : 'startTime';
    const order = Date.parse(a[key]) - Date.parse(b[key]) || a.id - b.id;
    return direction === 'asc' ? order : -order;
  });
}

function reservationMatches(item: ReservationRecord, url: URL): boolean {
  const statuses = url.searchParams.getAll('status');
  const from = url.searchParams.get('from');
  const to = url.searchParams.get('to');
  return (
    (statuses.length === 0 || statuses.includes(item.status)) &&
    (from === null || Date.parse(item.endTime) > Date.parse(from)) &&
    (to === null || Date.parse(item.startTime) < Date.parse(to))
  );
}

const studentHandlers = [
  http.post(`${BASE}/auth/login`, async ({ request }) => {
    const body = (await request.json()) as { email?: string; password?: string };
    const found = state.accounts.find(
      (item) => item.account.email === body.email?.trim().toLowerCase() && item.password === body.password,
    );
    if (found === undefined) {
      return problem(401, 'INVALID_CREDENTIALS', 'The email or password is incorrect.');
    }
    return HttpResponse.json(
      { accessToken: found.token, tokenType: 'Bearer', expiresIn: 3600 },
      { headers: { 'Cache-Control': 'no-store' } },
    );
  }),

  http.post(`${BASE}/auth/register`, async ({ request }) => {
    const body = (await request.json()) as { email: string; password: string; fullName: string };
    const email = body.email.trim().toLowerCase();
    if (state.accounts.some((item) => item.account.email === email)) {
      return problem(409, 'DUPLICATE_EMAIL', 'An account with this email already exists.');
    }
    const id = state.nextAccountId++;
    const account: UserAccount = { id, email, fullName: body.fullName, role: 'STUDENT' };
    state.accounts.push({ account, password: body.password, token: `test-token-for-student-${String(id)}` });
    return HttpResponse.json(account, { status: 201 });
  }),

  http.get(`${BASE}/users/me`, ({ request }) => {
    const account = accountOf(request);
    return account === null ? unauthorized() : HttpResponse.json(account);
  }),

  http.get(`${BASE}/rooms`, ({ request }) => {
    if (accountOf(request) === null) {
      return unauthorized();
    }
    const url = new URL(request.url);
    const matching = state.rooms.filter((item) => item.active && roomMatches(item, url)).map(summaryOf);
    return HttpResponse.json(page(sortRooms(matching, url.searchParams.get('sort')), url));
  }),

  http.get(`${BASE}/rooms/:id`, ({ request, params }) => {
    if (accountOf(request) === null) {
      return unauthorized();
    }
    const found = findRoom(params.id);
    return found?.active === true
      ? HttpResponse.json(detailsOf(found))
      : problem(404, 'RESOURCE_NOT_FOUND', 'Room not found.');
  }),

  http.get(`${BASE}/rooms/:id/seats`, ({ request, params }) => {
    if (accountOf(request) === null) {
      return unauthorized();
    }
    const found = findRoom(params.id);
    return found?.active === true
      ? HttpResponse.json(activeSeatsOf(found).map(studentSeat))
      : problem(404, 'RESOURCE_NOT_FOUND', 'Room not found.');
  }),

  http.get(`${BASE}/rooms/:id/availability`, ({ request, params }) => {
    if (accountOf(request) === null) {
      return unauthorized();
    }
    const found = findRoom(params.id);
    if (found?.active !== true) {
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
    const seats = activeSeatsOf(found);
    return HttpResponse.json({
      roomId: found.id,
      roomCode: found.code,
      roomName: found.name,
      startTime: new Date(start).toISOString().replace('.000Z', 'Z'),
      endTime: new Date(end).toISOString().replace('.000Z', 'Z'),
      activeSeats: seats.length,
      availableSeats: seats
        .filter((seat) => !taken.has(seat.id))
        .map(({ id, label, hasPowerOutlet, nearWindow }) => ({ id, label, hasPowerOutlet, nearWindow })),
    });
  }),

  http.get(`${BASE}/reservations/my`, ({ request }) => {
    const account = accountOf(request);
    if (account === null) {
      return unauthorized();
    }
    const url = new URL(request.url);
    const matching = state.reservations.filter(
      (item) => item.userId === account.id && reservationMatches(item, url),
    );
    return HttpResponse.json(
      page(sortReservations(matching, url.searchParams.get('sort')).map(toStudentReservation), url),
    );
  }),

  http.get(`${BASE}/reservations/:id`, ({ request, params }) => {
    const account = accountOf(request);
    if (account === null) {
      return unauthorized();
    }
    const found = state.reservations.find(
      (item) => item.id === Number(params.id) && item.userId === account.id,
    );
    return found === undefined
      ? problem(404, 'RESOURCE_NOT_FOUND', 'Reservation not found.')
      : HttpResponse.json(toStudentReservation(found));
  }),

  http.post(`${BASE}/reservations`, async ({ request }) => {
    const account = accountOf(request);
    if (account === null) {
      return unauthorized();
    }
    const body = (await request.json()) as { seatId: number; startTime: string; endTime: string };
    const found = findSeat(body.seatId);
    if (found === undefined || !found.seat.active || !found.room.active) {
      return problem(404, 'RESOURCE_NOT_FOUND', 'Seat not found.');
    }
    const { room: target, seat } = found;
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
      userId: account.id,
    });
    return HttpResponse.json(reservation, {
      status: 201,
      headers: { Location: `http://localhost:3000${BASE}/reservations/${String(reservation.id)}` },
    });
  }),

  http.delete(`${BASE}/reservations/:id`, ({ request, params }) => {
    const account = accountOf(request);
    if (account === null) {
      return unauthorized();
    }
    const found = state.reservations.find(
      (item) => item.id === Number(params.id) && item.userId === account.id,
    );
    if (found === undefined) {
      return problem(404, 'RESOURCE_NOT_FOUND', 'Reservation not found.');
    }
    if (found.status !== 'CONFIRMED') {
      return problem(409, 'RESERVATION_NOT_CANCELLABLE', 'Only a confirmed reservation can be cancelled.');
    }
    const cancelled = changeReservation(found.id, {
      status: 'CANCELLED',
      cancelledAt: '2026-11-16T17:00:00Z',
      cancelledBy: 'OWNER',
    });
    return HttpResponse.json(cancelled);
  }),

  http.post(`${BASE}/reservations/:id/check-in`, ({ request, params }) => {
    const account = accountOf(request);
    if (account === null) {
      return unauthorized();
    }
    const found = state.reservations.find(
      (item) => item.id === Number(params.id) && item.userId === account.id,
    );
    if (found === undefined) {
      return problem(404, 'RESOURCE_NOT_FOUND', 'Reservation not found.');
    }
    if (found.status !== 'CONFIRMED') {
      return problem(409, 'INVALID_STATUS_TRANSITION', 'Only a confirmed reservation can be checked in to.');
    }
    return HttpResponse.json(
      changeReservation(found.id, { status: 'CHECKED_IN', checkedInAt: '2026-11-16T17:00:00Z' }),
    );
  }),
];

const ROOM_MEMBERS = [
  'code',
  'name',
  'floor',
  'roomType',
  'description',
  'openingHours',
  'amenities',
] as const;

const adminHandlers = [
  http.get(`${BASE}/admin/rooms`, ({ request }) => {
    const caller = administrator(request);
    if (caller instanceof Response) {
      return caller;
    }
    const url = new URL(request.url);
    const active = url.searchParams.get('active');
    const matching = state.rooms
      .filter((item) => (active === null || String(item.active) === active) && roomMatches(item, url))
      .map(adminSummaryOf);
    return HttpResponse.json(page(sortRooms(matching, url.searchParams.get('sort')), url));
  }),

  http.get(`${BASE}/admin/rooms/:id`, ({ request, params }) => {
    const caller = administrator(request);
    if (caller instanceof Response) {
      return caller;
    }
    const found = findRoom(params.id);
    return found === undefined
      ? problem(404, 'RESOURCE_NOT_FOUND', `Room ${String(params.id)} not found.`)
      : HttpResponse.json(adminDetailsOf(found));
  }),

  http.post(`${BASE}/admin/rooms`, async ({ request }) => {
    const caller = administrator(request);
    if (caller instanceof Response) {
      return caller;
    }
    const body = (await request.json()) as Record<string, unknown>;
    if (unknownMembers(body, [...ROOM_MEMBERS, 'active'])) {
      return malformed();
    }
    const code = String(body.code).trim().toUpperCase();
    if (state.rooms.some((item) => item.code === code)) {
      return problem(409, 'DUPLICATE_ROOM_CODE', `A room with code ${code} already exists.`);
    }
    const description = typeof body.description === 'string' ? body.description.trim() : '';
    const hours = body.openingHours as { opensAt: string; closesAt: string };
    const created: RoomRecord = {
      id: state.nextRoomId++,
      code,
      name: String(body.name).trim(),
      floor: Number(body.floor),
      roomType: body.roomType as RoomType,
      description: description === '' ? null : description,
      openingHours: {
        opensAt: `${hours.opensAt.slice(0, 5)}:00`,
        closesAt: `${hours.closesAt.slice(0, 5)}:00`,
      },
      amenities: (body.amenities as Amenity[] | undefined) ?? [],
      active: body.active !== false,
      version: 0,
      createdAt: now(),
      updatedAt: now(),
      seats: [],
    };
    state.rooms.push(created);
    return HttpResponse.json(adminDetailsOf(created), {
      status: 201,
      headers: { Location: `http://localhost:3000${BASE}/admin/rooms/${String(created.id)}` },
    });
  }),

  http.patch(`${BASE}/admin/rooms/:id`, async ({ request, params }) => {
    const caller = administrator(request);
    if (caller instanceof Response) {
      return caller;
    }
    const body = (await request.json()) as Record<string, unknown>;
    if ('active' in body) {
      return problem(400, 'VALIDATION_FAILED', 'The request is invalid.', {
        fieldErrors: [
          { field: 'active', message: "can't be changed here: use PATCH /api/v1/admin/rooms/<id>/status" },
        ],
      });
    }
    if (unknownMembers(body, [...ROOM_MEMBERS, 'version'])) {
      return malformed();
    }
    const found = findRoom(params.id);
    if (found === undefined) {
      return problem(404, 'RESOURCE_NOT_FOUND', `Room ${String(params.id)} not found.`);
    }
    if (body.version !== found.version) {
      return staleVersion('Room', found.id, found.version, body.version);
    }
    const code = typeof body.code === 'string' ? body.code.trim().toUpperCase() : found.code;
    if (state.rooms.some((item) => item.id !== found.id && item.code === code)) {
      return problem(409, 'DUPLICATE_ROOM_CODE', `A room with code ${code} already exists.`);
    }
    const hours = body.openingHours as { opensAt: string; closesAt: string } | undefined;
    const description = typeof body.description === 'string' ? body.description.trim() : undefined;
    const next: RoomRecord = {
      ...found,
      code,
      name: typeof body.name === 'string' ? body.name.trim() : found.name,
      floor: typeof body.floor === 'number' ? body.floor : found.floor,
      roomType: (body.roomType as RoomType | undefined) ?? found.roomType,
      description: description === undefined ? found.description : description === '' ? null : description,
      openingHours:
        hours === undefined
          ? found.openingHours
          : { opensAt: `${hours.opensAt.slice(0, 5)}:00`, closesAt: `${hours.closesAt.slice(0, 5)}:00` },
      amenities: (body.amenities as Amenity[] | undefined) ?? found.amenities,
    };
    const changed = JSON.stringify({ ...next, seats: [] }) !== JSON.stringify({ ...found, seats: [] });
    const saved = changed ? { ...next, version: found.version + 1, updatedAt: now() } : found;
    replaceRoom(saved);
    return HttpResponse.json(adminDetailsOf(saved));
  }),

  http.patch(`${BASE}/admin/rooms/:id/status`, async ({ request, params }) => {
    const caller = administrator(request);
    if (caller instanceof Response) {
      return caller;
    }
    const body = (await request.json()) as Record<string, unknown>;
    if (unknownMembers(body, ['active', 'version'])) {
      return malformed();
    }
    const found = findRoom(params.id);
    if (found === undefined) {
      return problem(404, 'RESOURCE_NOT_FOUND', `Room ${String(params.id)} not found.`);
    }
    if (body.version !== found.version) {
      return staleVersion('Room', found.id, found.version, body.version);
    }
    const active = body.active === true;
    if (
      !active &&
      found.active &&
      state.reservations.some((item) => item.room.id === found.id && stillActive(item))
    ) {
      return problem(
        409,
        'ROOM_HAS_ACTIVE_RESERVATIONS',
        `Room ${String(found.id)} has confirmed or checked-in reservations that haven't ended, so it can't be deactivated. Nothing was changed.`,
      );
    }
    const saved =
      active === found.active ? found : { ...found, active, version: found.version + 1, updatedAt: now() };
    replaceRoom(saved);
    return HttpResponse.json(adminDetailsOf(saved));
  }),

  http.post(`${BASE}/admin/rooms/:id/seats`, async ({ request, params }) => {
    const caller = administrator(request);
    if (caller instanceof Response) {
      return caller;
    }
    const body = (await request.json()) as {
      seats?: { label: string; hasPowerOutlet?: boolean; nearWindow?: boolean }[];
    };
    const found = findRoom(params.id);
    if (found === undefined) {
      return problem(404, 'RESOURCE_NOT_FOUND', `Room ${String(params.id)} not found.`);
    }
    const seats = body.seats ?? [];
    if (seats.length < 1 || seats.length > 200) {
      return problem(400, 'VALIDATION_FAILED', 'The request is invalid.', {
        fieldErrors: [{ field: 'seats', message: 'must list 1 to 200 seats' }],
      });
    }
    const labels = seats.map((seat) => seat.label.trim().toUpperCase());
    const repeated = labels.flatMap((label, index) => {
      const first = labels.indexOf(label);
      return first < index
        ? [
            {
              field: `seats[${String(index)}].label`,
              message: `repeats the label of seats[${String(first)}]`,
            },
          ]
        : [];
    });
    if (repeated.length > 0) {
      return problem(400, 'VALIDATION_FAILED', 'The request is invalid.', { fieldErrors: repeated });
    }
    const taken = labels.filter((label) => found.seats.some((seat) => seat.label === label));
    if (taken.length > 0) {
      return problem(
        409,
        'DUPLICATE_SEAT_LABEL',
        `Room ${String(found.id)} already has seats labelled ${taken.join(', ')}. No seat was created.`,
      );
    }
    const created: SeatRecord[] = seats.map((seat, index) => ({
      id: state.nextSeatId++,
      roomId: found.id,
      label: labels[index] ?? seat.label,
      hasPowerOutlet: seat.hasPowerOutlet === true,
      nearWindow: seat.nearWindow === true,
      active: true,
      version: 0,
    }));
    replaceRoom({ ...found, seats: [...found.seats, ...created] });
    return HttpResponse.json(created.map(adminSeatOf), { status: 201 });
  }),

  http.patch(`${BASE}/admin/seats/:id`, async ({ request, params }) => {
    const caller = administrator(request);
    if (caller instanceof Response) {
      return caller;
    }
    const body = (await request.json()) as Record<string, unknown>;
    if ('roomId' in body) {
      return problem(400, 'VALIDATION_FAILED', 'The request is invalid.', {
        fieldErrors: [{ field: 'roomId', message: "can't be changed: a seat stays in its room for life" }],
      });
    }
    if (unknownMembers(body, ['label', 'hasPowerOutlet', 'nearWindow', 'active', 'version'])) {
      return malformed();
    }
    const found = findSeat(params.id);
    if (found === undefined) {
      return problem(404, 'RESOURCE_NOT_FOUND', `Seat ${String(params.id)} not found.`);
    }
    const { room: owner, seat } = found;
    if (body.version !== seat.version) {
      return staleVersion('Seat', seat.id, seat.version, body.version);
    }
    if (
      body.active === false &&
      seat.active &&
      state.reservations.some((item) => item.seat.id === seat.id && stillActive(item))
    ) {
      return problem(
        409,
        'SEAT_HAS_ACTIVE_RESERVATIONS',
        `Seat ${String(seat.id)} has confirmed or checked-in reservations that haven't ended, so it can't be retired. Nothing was changed.`,
      );
    }
    const label = typeof body.label === 'string' ? body.label.trim().toUpperCase() : seat.label;
    if (owner.seats.some((other) => other.id !== seat.id && other.label === label)) {
      return problem(
        409,
        'DUPLICATE_SEAT_LABEL',
        `Room ${String(owner.id)} already has a seat labelled ${label}.`,
      );
    }
    const next: SeatRecord = {
      ...seat,
      label,
      hasPowerOutlet: typeof body.hasPowerOutlet === 'boolean' ? body.hasPowerOutlet : seat.hasPowerOutlet,
      nearWindow: typeof body.nearWindow === 'boolean' ? body.nearWindow : seat.nearWindow,
      active: typeof body.active === 'boolean' ? body.active : seat.active,
    };
    const saved =
      JSON.stringify(next) === JSON.stringify(seat) ? seat : { ...next, version: seat.version + 1 };
    replaceSeat(saved);
    return HttpResponse.json(adminSeatOf(saved));
  }),

  http.get(`${BASE}/admin/reservations`, ({ request }) => {
    const caller = administrator(request);
    if (caller instanceof Response) {
      return caller;
    }
    const url = new URL(request.url);
    const userId = url.searchParams.get('userId');
    const roomId = url.searchParams.get('roomId');
    const seatId = url.searchParams.get('seatId');
    const matching = state.reservations.filter(
      (item) =>
        (userId === null || item.userId === Number(userId)) &&
        (roomId === null || item.room.id === Number(roomId)) &&
        (seatId === null || item.seat.id === Number(seatId)) &&
        reservationMatches(item, url),
    );
    return HttpResponse.json(
      page(sortReservations(matching, url.searchParams.get('sort')).map(toAdminReservation), url),
    );
  }),

  http.delete(`${BASE}/admin/reservations/:id`, ({ request, params }) => {
    const caller = administrator(request);
    if (caller instanceof Response) {
      return caller;
    }
    const found = state.reservations.find((item) => item.id === Number(params.id));
    if (found === undefined) {
      return problem(404, 'RESOURCE_NOT_FOUND', `Reservation ${String(params.id)} not found.`);
    }
    const reason = new URL(request.url).searchParams.get('reason');
    if (reason !== null && (reason.length > 255 || /\p{Cc}/u.test(reason))) {
      return problem(400, 'VALIDATION_FAILED', 'The request is invalid.', {
        fieldErrors: [{ field: 'reason', message: 'must be at most 255 characters' }],
      });
    }
    if (found.status !== 'CONFIRMED' || Date.parse(found.endTime) <= Date.now()) {
      return problem(
        409,
        'RESERVATION_NOT_CANCELLABLE',
        'Only a confirmed reservation that hasn’t ended can be cancelled.',
      );
    }
    changeReservation(found.id, {
      status: 'CANCELLED',
      cancelledAt: now(),
      cancelledBy: 'ADMINISTRATOR',
      cancelledByUserId: caller.id,
      cancellationReason: reason === null || reason.trim() === '' ? null : reason.trim(),
    });
    const saved = state.reservations.find((item) => item.id === found.id);
    return saved === undefined
      ? problem(404, 'RESOURCE_NOT_FOUND', 'Gone.')
      : HttpResponse.json(toAdminReservation(saved));
  }),
];

export const handlers = [
  http.all(`${BASE}/*`, async ({ request }) => {
    await record(request);
    return undefined;
  }),
  ...adminHandlers,
  ...studentHandlers,
];
