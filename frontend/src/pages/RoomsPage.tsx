import { useState, type SubmitEvent } from 'react';
import { useSearchParams } from 'react-router';
import { useRoomsQuery } from '../api/queries';
import type { RoomSearch, RoomSort } from '../api/rooms';
import { AMENITIES, ROOM_TYPES, type Amenity, type RoomType } from '../api/types';
import { Button } from '../components/ui/Button';
import { EmptyState, ErrorState, LoadingState } from '../components/ui/feedback';
import { Checkbox, FieldGroup, SelectField, TextField } from '../components/ui/form';
import { Card, CardHeader, PageHeader } from '../components/ui/layout';
import { Pagination } from '../components/ui/Pagination';
import { AMENITY_LABELS, ROOM_TYPE_LABELS } from '../features/rooms/labels';
import { RoomCard } from '../features/rooms/RoomCard';
import {
  hasRoomFilters,
  ROOM_PAGE_SIZES,
  roomSearchFromParams,
  roomSearchToParams,
} from '../features/rooms/roomSearchParams';
import { useDocumentTitle } from '../hooks/useDocumentTitle';
import styles from './Page.module.css';

const SORTS: readonly { value: RoomSort; label: string }[] = [
  { value: 'code,asc', label: 'Room code (A–Z)' },
  { value: 'name,asc', label: 'Name (A–Z)' },
  { value: 'name,desc', label: 'Name (Z–A)' },
  { value: 'floor,asc', label: 'Floor (lowest first)' },
  { value: 'floor,desc', label: 'Floor (highest first)' },
  { value: 'type,asc', label: 'Room type' },
];

interface FiltersProps {
  readonly search: RoomSearch;
  readonly onChange: (search: RoomSearch) => void;
}

/**
 * A number field's text while it's being typed, and the URL value it was typed against: when the URL
 * changes elsewhere ("Clear", the back button), the field shows the URL's value again. No remount, so
 * focus stays where it is.
 */
function useDraft(urlValue: number | undefined): [string, (text: string) => void] {
  const fromUrl = urlValue === undefined ? '' : String(urlValue);
  const [draft, setDraft] = useState({ text: fromUrl, against: fromUrl });
  return [
    draft.against === fromUrl ? draft.text : fromUrl,
    (text: string) => {
      setDraft({ text, against: fromUrl });
    },
  ];
}

/**
 * The filters. Choices apply at once; the number fields apply when they lose focus or on Enter, so typing
 * "12" doesn't search for floor 1 first. The page's URL holds the search.
 */
function RoomFilters({ search, onChange }: FiltersProps) {
  const [floor, setFloor] = useDraft(search.floor);
  const [minSeats, setMinSeats] = useDraft(search.minSeats);

  const applyNumbers = () => {
    const parsedFloor = /^-?\d+$/.test(floor.trim()) ? Number(floor.trim()) : undefined;
    const parsedSeats = /^\d+$/.test(minSeats.trim()) ? Number(minSeats.trim()) : undefined;
    if (parsedFloor !== search.floor || parsedSeats !== search.minSeats) {
      onChange({ ...search, floor: parsedFloor, minSeats: parsedSeats, page: 0 });
    }
  };

  const submit = (event: SubmitEvent<HTMLFormElement>) => {
    event.preventDefault();
    applyNumbers();
  };

  const toggleAmenity = (amenity: Amenity, checked: boolean) => {
    const amenities = checked
      ? AMENITIES.filter((item) => item === amenity || search.amenities.includes(item))
      : search.amenities.filter((item) => item !== amenity);
    onChange({ ...search, amenities, page: 0 });
  };

  return (
    <form className={styles.filters} onSubmit={submit} aria-label="Room filters">
      <SelectField
        label="Room type"
        value={search.type ?? ''}
        onChange={(event) => {
          const value = event.target.value;
          onChange({ ...search, type: value === '' ? undefined : (value as RoomType), page: 0 });
        }}
      >
        <option value="">Any type</option>
        {ROOM_TYPES.map((type) => (
          <option key={type} value={type}>
            {ROOM_TYPE_LABELS[type]}
          </option>
        ))}
      </SelectField>
      <TextField
        label="Floor"
        type="number"
        inputMode="numeric"
        step={1}
        value={floor}
        placeholder="Any floor"
        onChange={(event) => {
          setFloor(event.target.value);
        }}
        onBlur={applyNumbers}
      />
      <TextField
        label="At least this many seats"
        type="number"
        inputMode="numeric"
        min={0}
        step={1}
        value={minSeats}
        placeholder="Any size"
        hint="The room’s capacity, not the seats free at a given time."
        onChange={(event) => {
          setMinSeats(event.target.value);
        }}
        onBlur={applyNumbers}
      />
      <FieldGroup legend="Amenities (all of them)">
        <div className={styles.checkboxes}>
          {AMENITIES.map((amenity) => (
            <Checkbox
              key={amenity}
              label={AMENITY_LABELS[amenity]}
              checked={search.amenities.includes(amenity)}
              onChange={(event) => {
                toggleAmenity(amenity, event.target.checked);
              }}
            />
          ))}
        </div>
      </FieldGroup>
      {/* Enter in a number field applies it; the button does the same for pointer users. */}
      <Button type="submit" variant="secondary" fullWidth>
        Apply
      </Button>
    </form>
  );
}

/** GET /api/v1/rooms with the backend's filters, sorting and paging; the URL holds the search. */
export function RoomsPage() {
  useDocumentTitle('Browse rooms');
  const [params, setParams] = useSearchParams();
  const search = roomSearchFromParams(params);
  const rooms = useRoomsQuery(search);

  const update = (next: RoomSearch) => {
    setParams(roomSearchToParams(next));
  };

  const filtered = hasRoomFilters(search);
  const page = rooms.data;
  const first = page === undefined ? 0 : page.page * page.size + 1;
  const last = page === undefined ? 0 : page.page * page.size + page.content.length;

  return (
    <>
      <PageHeader
        title="Browse rooms"
        description="Every study room that’s open for booking. Open a room to pick a time and see its free seats."
      />
      <div className={styles.sidebarFirst}>
        <Card as="section" aria-labelledby="filters-heading">
          <CardHeader
            titleId="filters-heading"
            title="Filters"
            level={2}
            actions={
              filtered ? (
                <Button
                  variant="ghost"
                  size="sm"
                  onClick={() => {
                    update({
                      ...search,
                      floor: undefined,
                      type: undefined,
                      amenities: [],
                      minSeats: undefined,
                      page: 0,
                    });
                  }}
                >
                  Clear
                </Button>
              ) : undefined
            }
          />
          <RoomFilters search={search} onChange={update} />
        </Card>
        <section aria-labelledby="results-heading">
          <div className={styles.toolbar}>
            <h2 id="results-heading" className={styles.count} aria-live="polite">
              {page === undefined
                ? 'Rooms'
                : page.totalElements === 0
                  ? 'No rooms'
                  : `${String(page.totalElements)} ${page.totalElements === 1 ? 'room' : 'rooms'}${
                      page.totalPages > 1 ? ` · showing ${String(first)}–${String(last)}` : ''
                    }`}
            </h2>
            <div className={styles.inlineFilters} style={{ marginBottom: 0 }}>
              <SelectField
                label="Sort by"
                value={search.sort}
                onChange={(event) => {
                  update({ ...search, sort: event.target.value as RoomSort, page: 0 });
                }}
              >
                {SORTS.map((sort) => (
                  <option key={sort.value} value={sort.value}>
                    {sort.label}
                  </option>
                ))}
              </SelectField>
              <SelectField
                label="Per page"
                value={String(search.size)}
                onChange={(event) => {
                  update({ ...search, size: Number(event.target.value), page: 0 });
                }}
              >
                {ROOM_PAGE_SIZES.map((size) => (
                  <option key={size} value={String(size)}>
                    {size}
                  </option>
                ))}
              </SelectField>
            </div>
          </div>
          {rooms.isPending && <LoadingState label="Loading rooms…" />}
          {rooms.isError && (
            <ErrorState
              error={rooms.error}
              onRetry={() => void rooms.refetch()}
              retrying={rooms.isFetching}
            />
          )}
          {page?.content.length === 0 && !rooms.isError && (
            <EmptyState
              title={filtered ? 'No rooms match these filters' : 'No rooms are open for booking'}
              action={
                filtered ? (
                  <Button
                    variant="secondary"
                    onClick={() => {
                      update({
                        ...search,
                        floor: undefined,
                        type: undefined,
                        amenities: [],
                        minSeats: undefined,
                        page: 0,
                      });
                    }}
                  >
                    Clear filters
                  </Button>
                ) : undefined
              }
            >
              {filtered ? 'Try fewer filters, or another floor.' : 'Check back later.'}
            </EmptyState>
          )}
          {page !== undefined && page.content.length > 0 && (
            <>
              <ul
                className={rooms.isPlaceholderData ? `${styles.grid} ${styles.updating}` : styles.grid}
                aria-busy={rooms.isPlaceholderData}
              >
                {page.content.map((room) => (
                  <li key={room.id} style={{ display: 'flex' }}>
                    <RoomCard room={room} />
                  </li>
                ))}
              </ul>
              <Pagination
                page={page.page}
                totalPages={page.totalPages}
                label="Room pages"
                onPageChange={(next) => {
                  update({ ...search, page: next });
                  window.scrollTo({ top: 0 });
                }}
              />
            </>
          )}
        </section>
      </div>
    </>
  );
}
