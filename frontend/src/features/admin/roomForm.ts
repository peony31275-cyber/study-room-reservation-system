import type { AdminRoomDetails, CreateRoomRequest, UpdateRoomRequest } from '../../api/admin';
import { AMENITIES, ROOM_TYPES, type Amenity, type RoomType } from '../../api/types';

/**
 * The room form: its values as typed, the backend's own rules for them (com.studyroom.room.RoomInputRules
 * and the request records' constraints), and the requests built from them. The server checks everything
 * again; these checks only save a round trip and say what's wrong next to the field.
 */
export interface RoomFormValues {
  readonly code: string;
  readonly name: string;
  readonly floor: string;
  readonly roomType: RoomType | '';
  readonly description: string;
  /** "HH:mm", as an <input type="time"> gives it. */
  readonly opensAt: string;
  readonly closesAt: string;
  readonly amenities: readonly Amenity[];
  /** New rooms only: open to students at once. */
  readonly active: boolean;
}

export type RoomField = Exclude<keyof RoomFormValues, 'active'>;
export type RoomFormErrors = Partial<Record<RoomField, string>>;

export const CODE_MAX_LENGTH = 20;
export const NAME_MAX_LENGTH = 100;
export const DESCRIPTION_MAX_LENGTH = 500;
export const LOWEST_FLOOR = -10;
export const HIGHEST_FLOOR = 200;

const IDENTIFIER = /^[A-Za-z0-9]+(-[A-Za-z0-9]+)*$/;
const CONTROL = /\p{Cc}/u;
const CONTROL_EXCEPT_LINE_BREAKS = /[^\P{Cc}\r\n]/u;
const TIME = /^([01]\d|2[0-3]):[0-5]\d$/;

/** New rooms start inactive, so their seats can be added before students see them. */
export const EMPTY_ROOM_FORM: RoomFormValues = {
  code: '',
  name: '',
  floor: '',
  roomType: '',
  description: '',
  opensAt: '08:00',
  closesAt: '22:00',
  amenities: [],
  active: false,
};

/** "08:00:00" from the API as "08:00" for the form. */
export function hhmm(time: string): string {
  return time.slice(0, 5);
}

export function roomFormValues(room: AdminRoomDetails): RoomFormValues {
  return {
    code: room.code,
    name: room.name,
    floor: String(room.floor),
    roomType: room.roomType,
    description: room.description ?? '',
    opensAt: hhmm(room.openingHours.opensAt),
    closesAt: hhmm(room.openingHours.closesAt),
    amenities: AMENITIES.filter((amenity) => room.amenities.includes(amenity)),
    active: room.active,
  };
}

/** The code as the backend stores it: trimmed and upper-case. */
export function normalizeCode(code: string): string {
  return code.trim().toUpperCase();
}

export function validateRoomForm(values: RoomFormValues): RoomFormErrors {
  const errors: RoomFormErrors = {};
  const code = values.code.trim();
  if (code === '') {
    errors.code = 'Enter a room code.';
  } else if (code.length > CODE_MAX_LENGTH) {
    errors.code = `Use at most ${String(CODE_MAX_LENGTH)} characters.`;
  } else if (!IDENTIFIER.test(code)) {
    errors.code = 'Use letters and digits, with single hyphens between them (such as L2-Q03).';
  }

  const name = values.name.trim();
  if (name === '') {
    errors.name = 'Enter a name.';
  } else if (name.length > NAME_MAX_LENGTH) {
    errors.name = `Use at most ${String(NAME_MAX_LENGTH)} characters.`;
  } else if (CONTROL.test(name)) {
    errors.name = 'Use one line, without tabs or other control characters.';
  }

  const floor = values.floor.trim();
  if (floor === '') {
    errors.floor = 'Enter the floor.';
  } else if (!/^-?\d+$/.test(floor) || Number(floor) < LOWEST_FLOOR || Number(floor) > HIGHEST_FLOOR) {
    errors.floor = `Enter a whole number from ${String(LOWEST_FLOOR)} to ${String(HIGHEST_FLOOR)}.`;
  }

  if (values.roomType === '' || !(ROOM_TYPES as readonly string[]).includes(values.roomType)) {
    errors.roomType = 'Choose the room type.';
  }

  const description = values.description.trim();
  if (description.length > DESCRIPTION_MAX_LENGTH) {
    errors.description = `Use at most ${String(DESCRIPTION_MAX_LENGTH)} characters (now ${String(description.length)}).`;
  } else if (CONTROL_EXCEPT_LINE_BREAKS.test(description)) {
    errors.description = 'Line breaks are fine; tabs and other control characters aren’t.';
  }

  if (!TIME.test(values.opensAt)) {
    errors.opensAt = 'Enter the opening time, in whole minutes.';
  }
  if (!TIME.test(values.closesAt)) {
    errors.closesAt = 'Enter the closing time, in whole minutes.';
  } else if (TIME.test(values.opensAt) && values.closesAt <= values.opensAt) {
    errors.closesAt = 'Close after opening: opening hours can’t cross midnight.';
  }
  return errors;
}

export function hasRoomErrors(errors: RoomFormErrors): boolean {
  return Object.values<string | undefined>(errors).some((message) => message !== undefined);
}

function sortedAmenities(amenities: readonly Amenity[]): Amenity[] {
  return AMENITIES.filter((amenity) => amenities.includes(amenity));
}

/** POST /api/v1/admin/rooms, from valid values. A blank description is left out. */
export function createRequestOf(values: RoomFormValues): CreateRoomRequest {
  const description = values.description.trim();
  return {
    code: normalizeCode(values.code),
    name: values.name.trim(),
    floor: Number(values.floor.trim()),
    roomType: values.roomType as RoomType,
    ...(description === '' ? {} : { description }),
    openingHours: { opensAt: values.opensAt, closesAt: values.closesAt },
    amenities: sortedAmenities(values.amenities),
    active: values.active,
  };
}

/** The fields whose values differ from the room the form was loaded from, as the backend would store them. */
export function changedRoomFields(base: AdminRoomDetails, values: RoomFormValues): RoomField[] {
  const from = roomFormValues(base);
  const changed: RoomField[] = [];
  if (normalizeCode(values.code) !== from.code) {
    changed.push('code');
  }
  if (values.name.trim() !== from.name) {
    changed.push('name');
  }
  const floor = values.floor.trim();
  if (floor === '' || Number(floor) !== base.floor) {
    changed.push('floor');
  }
  if (values.roomType !== from.roomType) {
    changed.push('roomType');
  }
  if (values.description.trim() !== from.description) {
    changed.push('description');
  }
  if (values.opensAt !== from.opensAt) {
    changed.push('opensAt');
  }
  if (values.closesAt !== from.closesAt) {
    changed.push('closesAt');
  }
  if (sortedAmenities(values.amenities).join() !== from.amenities.join()) {
    changed.push('amenities');
  }
  return changed;
}

/**
 * PATCH /api/v1/admin/rooms/{id}: only what changed, with the version the form was loaded at. Opening hours
 * go together (the backend needs both times); amenities as the complete new set; an emptied description
 * as "" (which removes it).
 */
export function updateRequestOf(base: AdminRoomDetails, values: RoomFormValues): UpdateRoomRequest {
  const changed = new Set(changedRoomFields(base, values));
  return {
    ...(changed.has('code') ? { code: normalizeCode(values.code) } : {}),
    ...(changed.has('name') ? { name: values.name.trim() } : {}),
    ...(changed.has('floor') ? { floor: Number(values.floor.trim()) } : {}),
    ...(changed.has('roomType') ? { roomType: values.roomType as RoomType } : {}),
    ...(changed.has('description') ? { description: values.description.trim() } : {}),
    ...(changed.has('opensAt') || changed.has('closesAt')
      ? { openingHours: { opensAt: values.opensAt, closesAt: values.closesAt } }
      : {}),
    ...(changed.has('amenities') ? { amenities: sortedAmenities(values.amenities) } : {}),
    version: base.version,
  };
}

/** Field names in the backend's fieldErrors, for the form's fields. */
const SERVER_FIELDS: Readonly<Record<string, RoomField>> = {
  code: 'code',
  name: 'name',
  floor: 'floor',
  roomType: 'roomType',
  description: 'description',
  'openingHours.opensAt': 'opensAt',
  'openingHours.closesAt': 'closesAt',
  openingHours: 'closesAt',
  amenities: 'amenities',
};

/** The server's field errors, on the form's fields; any it names that the form doesn't show are returned too. */
export function serverRoomErrors(fieldErrors: readonly { field: string; message: string }[]): {
  readonly errors: RoomFormErrors;
  readonly other: readonly string[];
} {
  const errors: RoomFormErrors = {};
  const other: string[] = [];
  for (const { field, message } of fieldErrors) {
    const target = SERVER_FIELDS[field];
    if (target === undefined) {
      other.push(`${field}: ${message}`);
    } else {
      errors[target] ??= message;
    }
  }
  return { errors, other };
}

export const ROOM_FIELD_LABELS: Readonly<Record<RoomField, string>> = {
  code: 'Code',
  name: 'Name',
  floor: 'Floor',
  roomType: 'Room type',
  description: 'Description',
  opensAt: 'Opens at',
  closesAt: 'Closes at',
  amenities: 'Amenities',
};

/** "Some fields need attention: Code, Name.", for the form's error summary. */
export function roomFormProblem(errors: RoomFormErrors): {
  readonly title: string;
  readonly message: string;
} {
  const fields = (Object.keys(errors) as RoomField[]).filter((field) => errors[field] !== undefined);
  return {
    title: 'Check the form',
    message: `Some fields need attention: ${fields.map((field) => ROOM_FIELD_LABELS[field]).join(', ')}.`,
  };
}
