import { describe, expect, it } from 'vitest';
import type { AdminRoomDetails } from '../../api/admin';
import {
  changedRoomFields,
  createRequestOf,
  EMPTY_ROOM_FORM,
  roomFormValues,
  serverRoomErrors,
  updateRequestOf,
  validateRoomForm,
  type RoomFormValues,
} from './roomForm';

const ROOM: AdminRoomDetails = {
  id: 1,
  code: 'Q01',
  name: 'Quiet Study 1',
  floor: 1,
  roomType: 'QUIET',
  description: 'Silent study.',
  openingHours: { opensAt: '08:00:00', closesAt: '22:00:00' },
  amenities: ['WHITEBOARD'],
  active: true,
  totalSeats: 6,
  activeSeats: 6,
  seats: [],
  version: 3,
  createdAt: '2026-11-01T16:00:00Z',
  updatedAt: '2026-11-01T16:00:00Z',
};

const VALID: RoomFormValues = {
  ...EMPTY_ROOM_FORM,
  code: ' l2-q05 ',
  name: '  West Reading Room ',
  floor: '2',
  roomType: 'QUIET',
  description: '  ',
  opensAt: '09:00',
  closesAt: '17:30',
  amenities: ['PROJECTOR', 'WHITEBOARD'],
};

describe('the room form’s rules, as the backend has them', () => {
  it('accepts a valid room', () => {
    expect(validateRoomForm(VALID)).toEqual({});
  });

  it('needs every required field', () => {
    expect(validateRoomForm({ ...EMPTY_ROOM_FORM, opensAt: '', closesAt: '' })).toEqual({
      code: 'Enter a room code.',
      name: 'Enter a name.',
      floor: 'Enter the floor.',
      roomType: 'Choose the room type.',
      opensAt: 'Enter the opening time, in whole minutes.',
      closesAt: 'Enter the closing time, in whole minutes.',
    });
  });

  it('checks the code’s format and length', () => {
    expect(validateRoomForm({ ...VALID, code: 'L2--Q05' }).code).toMatch(/single hyphens/);
    expect(validateRoomForm({ ...VALID, code: '-Q05' }).code).toMatch(/single hyphens/);
    expect(validateRoomForm({ ...VALID, code: 'Q 05' }).code).toMatch(/single hyphens/);
    expect(validateRoomForm({ ...VALID, code: 'Ä1' }).code).toMatch(/single hyphens/);
    expect(validateRoomForm({ ...VALID, code: 'A'.repeat(21) }).code).toBe('Use at most 20 characters.');
    expect(validateRoomForm({ ...VALID, code: 'A'.repeat(20) }).code).toBeUndefined();
  });

  it('keeps the name on one line and the description within 500 characters', () => {
    expect(validateRoomForm({ ...VALID, name: 'Two\tparts' }).name).toMatch(/one line/);
    expect(validateRoomForm({ ...VALID, name: 'x'.repeat(101) }).name).toBe('Use at most 100 characters.');
    expect(validateRoomForm({ ...VALID, description: 'Line one\nline two' }).description).toBeUndefined();
    expect(validateRoomForm({ ...VALID, description: 'Tab\there' }).description).toMatch(
      /Line breaks are fine/,
    );
    expect(validateRoomForm({ ...VALID, description: 'x'.repeat(501) }).description).toMatch(/at most 500/);
  });

  it('bounds the floor from -10 to 200, in whole numbers', () => {
    expect(validateRoomForm({ ...VALID, floor: '-10' }).floor).toBeUndefined();
    expect(validateRoomForm({ ...VALID, floor: '200' }).floor).toBeUndefined();
    expect(validateRoomForm({ ...VALID, floor: '201' }).floor).toMatch(/-10 to 200/);
    expect(validateRoomForm({ ...VALID, floor: '1.5' }).floor).toMatch(/whole number/);
  });

  it('needs the closing time after the opening time: hours never cross midnight', () => {
    expect(validateRoomForm({ ...VALID, opensAt: '22:00', closesAt: '08:00' }).closesAt).toMatch(
      /after opening/,
    );
    expect(validateRoomForm({ ...VALID, opensAt: '09:00', closesAt: '09:00' }).closesAt).toMatch(
      /after opening/,
    );
  });
});

describe('a new room’s request', () => {
  it('sends the values as the backend stores them, and leaves out a blank description', () => {
    expect(createRequestOf(VALID)).toEqual({
      code: 'L2-Q05',
      name: 'West Reading Room',
      floor: 2,
      roomType: 'QUIET',
      openingHours: { opensAt: '09:00', closesAt: '17:30' },
      amenities: ['WHITEBOARD', 'PROJECTOR'],
      active: false,
    });
  });
});

describe('a change’s request', () => {
  it('fills the form from the room', () => {
    expect(roomFormValues(ROOM)).toEqual({
      code: 'Q01',
      name: 'Quiet Study 1',
      floor: '1',
      roomType: 'QUIET',
      description: 'Silent study.',
      opensAt: '08:00',
      closesAt: '22:00',
      amenities: ['WHITEBOARD'],
      active: true,
    });
  });

  it('sends only what changed, with the version it’s based on', () => {
    const values = { ...roomFormValues(ROOM), name: 'Quiet Study One', code: 'q01' };
    expect(changedRoomFields(ROOM, values)).toEqual(['name']);
    expect(updateRequestOf(ROOM, values)).toEqual({ name: 'Quiet Study One', version: 3 });
  });

  it('sends both opening times when one changes, every amenity when one does, and "" to remove the description', () => {
    const values = {
      ...roomFormValues(ROOM),
      closesAt: '21:00',
      amenities: ['MONITOR' as const],
      description: ' ',
    };
    expect(updateRequestOf(ROOM, values)).toEqual({
      openingHours: { opensAt: '08:00', closesAt: '21:00' },
      amenities: ['MONITOR'],
      description: '',
      version: 3,
    });
  });

  it('counts a floor typed differently but equal as unchanged', () => {
    expect(changedRoomFields(ROOM, { ...roomFormValues(ROOM), floor: '01' })).toEqual([]);
  });

  it('never sends the status, which has its own endpoint', () => {
    const request = updateRequestOf(ROOM, { ...roomFormValues(ROOM), active: false, name: 'X' });
    expect(Object.keys(request)).toEqual(['name', 'version']);
  });
});

describe('the server’s field errors', () => {
  it('land on the form’s fields, and the rest are listed', () => {
    expect(
      serverRoomErrors([
        {
          field: 'openingHours.closesAt',
          message: 'must be after opensAt: opening hours can’t cross midnight',
        },
        { field: 'code', message: 'must be 1 to 20 characters long' },
        { field: 'version', message: 'must not be null' },
      ]),
    ).toEqual({
      errors: {
        closesAt: 'must be after opensAt: opening hours can’t cross midnight',
        code: 'must be 1 to 20 characters long',
      },
      other: ['version: must not be null'],
    });
  });
});
