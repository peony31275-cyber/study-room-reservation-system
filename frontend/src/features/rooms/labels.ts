import type { Amenity, RoomType } from '../../api/types';

export const ROOM_TYPE_LABELS: Readonly<Record<RoomType, string>> = {
  QUIET: 'Quiet study',
  GROUP: 'Group study',
  COMPUTER: 'Computer room',
};

export const AMENITY_LABELS: Readonly<Record<Amenity, string>> = {
  WHITEBOARD: 'Whiteboard',
  PROJECTOR: 'Projector',
  DISPLAY_SCREEN: 'Display screen',
  MONITOR: 'Monitor',
};

export function floorLabel(floor: number): string {
  return `Floor ${String(floor)}`;
}

export function seatCountLabel(count: number): string {
  return `${String(count)} ${count === 1 ? 'seat' : 'seats'}`;
}
