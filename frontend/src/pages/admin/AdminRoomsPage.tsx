import type { SubmitEvent } from 'react';
import { Link, useSearchParams } from 'react-router';
import type { AdminRoomSearch } from '../../api/admin';
import { useAdminRoomsQuery } from '../../api/adminQueries';
import type { RoomSort } from '../../api/rooms';
import { AMENITIES, ROOM_TYPES, type Amenity, type RoomType } from '../../api/types';
import { Breadcrumbs } from '../../components/ui/Breadcrumbs';
import { Button, ButtonLink } from '../../components/ui/Button';
import { EmptyState, ErrorState, LoadingState } from '../../components/ui/feedback';
import { Checkbox, FieldGroup, SelectField, TextField } from '../../components/ui/form';
import { Icon } from '../../components/ui/Icon';
import { Badge, PageHeader } from '../../components/ui/layout';
import { Pagination } from '../../components/ui/Pagination';
import table from '../../components/ui/Table.module.css';
import {
  adminRoomSearchFromParams,
  adminRoomSearchToParams,
  hasAdminRoomFilters,
  statusFilterOf,
} from '../../features/admin/adminRoomSearchParams';
import { AMENITY_LABELS, floorLabel, ROOM_TYPE_LABELS } from '../../features/rooms/labels';
import { ROOM_PAGE_SIZES } from '../../features/rooms/roomSearchParams';
import { useDocumentTitle } from '../../hooks/useDocumentTitle';
import { useDraft } from '../../hooks/useDraft';
import styles from './Admin.module.css';

const SORTS: readonly { value: RoomSort; label: string }[] = [
  { value: 'code,asc', label: 'Code (A–Z)' },
  { value: 'name,asc', label: 'Name (A–Z)' },
  { value: 'name,desc', label: 'Name (Z–A)' },
  { value: 'floor,asc', label: 'Floor (lowest first)' },
  { value: 'floor,desc', label: 'Floor (highest first)' },
  { value: 'type,asc', label: 'Room type' },
];

const CLEARED = {
  active: undefined,
  floor: undefined,
  type: undefined,
  amenities: [],
  minSeats: undefined,
  page: 0,
};

function RoomFilters({
  search,
  onChange,
}: {
  search: AdminRoomSearch;
  onChange: (search: AdminRoomSearch) => void;
}) {
  const [floor, setFloor] = useDraft(search.floor);
  const [minSeats, setMinSeats] = useDraft(search.minSeats);

  // Numbers apply when their field is left, or on Enter: typing "12" never searches floor 1 first.
  const applyNumbers = () => {
    const parsedFloor = /^-?\d+$/.test(floor.trim()) ? Number(floor.trim()) : undefined;
    const parsedSeats = /^\d+$/.test(minSeats.trim()) ? Number(minSeats.trim()) : undefined;
    if (parsedFloor !== search.floor || parsedSeats !== search.minSeats) {
      onChange({ ...search, floor: parsedFloor, minSeats: parsedSeats, page: 0 });
    }
  };

  const toggleAmenity = (amenity: Amenity, checked: boolean) => {
    const amenities = checked
      ? AMENITIES.filter((item) => item === amenity || search.amenities.includes(item))
      : search.amenities.filter((item) => item !== amenity);
    onChange({ ...search, amenities, page: 0 });
  };

  return (
    <form
      className={styles.filterBar}
      aria-label="Room filters"
      onSubmit={(event: SubmitEvent<HTMLFormElement>) => {
        event.preventDefault();
        applyNumbers();
      }}
    >
      <SelectField
        label="Status"
        value={statusFilterOf(search)}
        onChange={(event) => {
          const value = event.target.value;
          onChange({
            ...search,
            active: value === 'active' ? true : value === 'inactive' ? false : undefined,
            page: 0,
          });
        }}
      >
        <option value="all">Active and inactive</option>
        <option value="active">Active only</option>
        <option value="inactive">Inactive only</option>
      </SelectField>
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
        label="Seats in service, at least"
        type="number"
        inputMode="numeric"
        min={0}
        step={1}
        value={minSeats}
        placeholder="Any"
        onChange={(event) => {
          setMinSeats(event.target.value);
        }}
        onBlur={applyNumbers}
      />
      <div className={styles.filterWide}>
        <FieldGroup legend="Amenities (all of them)">
          <div className={styles.checkRow}>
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
      </div>
      <div className={styles.filterButton}>
        <Button type="submit" variant="secondary">
          Apply
        </Button>
      </div>
      {hasAdminRoomFilters(search) && (
        <div className={styles.filterButton}>
          <Button
            variant="ghost"
            onClick={() => {
              onChange({ ...search, ...CLEARED });
            }}
          >
            Clear filters
          </Button>
        </div>
      )}
    </form>
  );
}

/**
 * GET /api/v1/admin/rooms: every room, inactive ones included (never the student endpoint), with the
 * backend's filters, sorting and paging; the URL holds the search.
 */
export function AdminRoomsPage() {
  useDocumentTitle('Rooms · Administration');
  const [params, setParams] = useSearchParams();
  const search = adminRoomSearchFromParams(params);
  const rooms = useAdminRoomsQuery(search);
  const update = (next: AdminRoomSearch) => {
    setParams(adminRoomSearchToParams(next));
  };

  const page = rooms.data;
  const first = page === undefined ? 0 : page.page * page.size + 1;
  const last = page === undefined ? 0 : page.page * page.size + page.content.length;
  const filtered = hasAdminRoomFilters(search);

  return (
    <>
      <PageHeader
        eyebrow={<Breadcrumbs items={[{ label: 'Administration', to: '/admin' }, { label: 'Rooms' }]} />}
        title="Rooms"
        description="Every room, active or not. Open one to change its details and status, or manage its seats."
        actions={
          <ButtonLink to="/admin/rooms/new" variant="primary" icon={<Icon name="plus" size={18} />}>
            Add a room
          </ButtonLink>
        }
      />
      <RoomFilters search={search} onChange={update} />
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
          <div className={styles.toolbarControls}>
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
          <ErrorState error={rooms.error} onRetry={() => void rooms.refetch()} retrying={rooms.isFetching} />
        )}
        {page?.content.length === 0 && !rooms.isError && (
          <EmptyState
            icon="door"
            title={filtered ? 'No rooms match these filters' : 'No rooms yet'}
            action={
              filtered ? (
                <Button
                  variant="secondary"
                  onClick={() => {
                    update({ ...search, ...CLEARED });
                  }}
                >
                  Clear filters
                </Button>
              ) : (
                <ButtonLink to="/admin/rooms/new" variant="primary">
                  Add a room
                </ButtonLink>
              )
            }
          >
            {filtered ? 'Try other filters.' : 'Rooms you add appear here, inactive ones included.'}
          </EmptyState>
        )}
        {page !== undefined && page.content.length > 0 && (
          <>
            <div className={table.scroll}>
              <table
                className={rooms.isPlaceholderData ? `${table.table} ${table.updating}` : table.table}
                aria-busy={rooms.isPlaceholderData}
              >
                <caption className="visually-hidden">
                  Rooms, sorted by {SORTS.find((sort) => sort.value === search.sort)?.label ?? search.sort}
                </caption>
                <thead>
                  <tr>
                    <th scope="col">Room</th>
                    <th scope="col" className={table.hideSmall}>
                      Floor
                    </th>
                    <th scope="col" className={table.hideSmall}>
                      Type
                    </th>
                    <th scope="col">Seats in service</th>
                    <th scope="col" className={table.hideSmall}>
                      Amenities
                    </th>
                    <th scope="col">Status</th>
                    <th scope="col">
                      <span className="visually-hidden">Actions</span>
                    </th>
                  </tr>
                </thead>
                <tbody>
                  {page.content.map((room) => (
                    <tr key={room.id}>
                      <th scope="row">
                        <div className={table.primary}>
                          <Link to={`/admin/rooms/${String(room.id)}`}>{room.name}</Link>{' '}
                          <span className={table.secondary}>
                            {room.code}{' '}
                            <span className={table.smallOnly}>
                              {floorLabel(room.floor)} · {ROOM_TYPE_LABELS[room.roomType]}
                            </span>
                          </span>
                        </div>
                      </th>
                      <td className={`${table.hideSmall} ${table.numeric}`}>{room.floor}</td>
                      <td className={table.hideSmall}>{ROOM_TYPE_LABELS[room.roomType]}</td>
                      <td className={table.numeric}>
                        {room.activeSeats}
                        {room.totalSeats > room.activeSeats && (
                          <span className={table.secondary}> of {room.totalSeats}</span>
                        )}
                      </td>
                      <td className={table.hideSmall}>
                        {room.amenities.length === 0 ? (
                          <span className={table.muted}>None</span>
                        ) : (
                          room.amenities.map((amenity) => AMENITY_LABELS[amenity]).join(', ')
                        )}
                      </td>
                      <td>
                        <Badge tone={room.active ? 'green' : 'amber'}>
                          {room.active ? 'Active' : 'Inactive'}
                        </Badge>
                      </td>
                      <td className={table.actions}>
                        <Link to={`/admin/rooms/${String(room.id)}/edit`}>
                          Edit <span className="visually-hidden">{room.code}</span>
                        </Link>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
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
    </>
  );
}
