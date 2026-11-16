import { AMENITIES, ROOM_TYPES, type Amenity, type RoomType } from '../../api/types';
import { Checkbox, FieldGroup, SelectField, TextAreaField, TextField } from '../../components/ui/form';
import styles from '../../pages/admin/Admin.module.css';
import { AMENITY_LABELS, ROOM_TYPE_LABELS } from '../rooms/labels';
import {
  CODE_MAX_LENGTH,
  DESCRIPTION_MAX_LENGTH,
  HIGHEST_FLOOR,
  LOWEST_FLOOR,
  NAME_MAX_LENGTH,
  type RoomFormErrors,
  type RoomFormValues,
} from './roomForm';

interface RoomFormFieldsProps {
  readonly mode: 'create' | 'edit';
  readonly values: RoomFormValues;
  readonly errors: RoomFormErrors;
  readonly disabled?: boolean;
  readonly onChange: (values: RoomFormValues) => void;
}

/**
 * The room's fields, as CreateRoomRequest and UpdateRoomRequest have them. The status isn't one of them
 * when editing: it has its own action on the room's page (and its own endpoint).
 */
export function RoomFormFields({ mode, values, errors, disabled = false, onChange }: RoomFormFieldsProps) {
  const set = <K extends keyof RoomFormValues>(key: K, value: RoomFormValues[K]) => {
    onChange({ ...values, [key]: value });
  };
  const toggleAmenity = (amenity: Amenity, checked: boolean) => {
    set(
      'amenities',
      checked
        ? AMENITIES.filter((item) => item === amenity || values.amenities.includes(item))
        : values.amenities.filter((item) => item !== amenity),
    );
  };
  return (
    <div className={styles.formGrid}>
      <TextField
        label="Code"
        required
        value={values.code}
        autoComplete="off"
        spellCheck={false}
        maxLength={CODE_MAX_LENGTH + 20}
        disabled={disabled}
        hint="Unique. Letters and digits, with single hyphens between them, such as L2-Q03; stored upper-case."
        error={errors.code}
        onChange={(event) => {
          set('code', event.target.value);
        }}
      />
      <TextField
        label="Name"
        required
        value={values.name}
        autoComplete="off"
        maxLength={NAME_MAX_LENGTH + 20}
        disabled={disabled}
        hint={`What students see. One line, up to ${String(NAME_MAX_LENGTH)} characters.`}
        error={errors.name}
        onChange={(event) => {
          set('name', event.target.value);
        }}
      />
      <TextField
        label="Floor"
        required
        type="number"
        inputMode="numeric"
        step={1}
        min={LOWEST_FLOOR}
        max={HIGHEST_FLOOR}
        value={values.floor}
        disabled={disabled}
        hint={`A whole number from ${String(LOWEST_FLOOR)} to ${String(HIGHEST_FLOOR)}.`}
        error={errors.floor}
        onChange={(event) => {
          set('floor', event.target.value);
        }}
      />
      <SelectField
        label="Room type"
        value={values.roomType}
        disabled={disabled}
        error={errors.roomType}
        onChange={(event) => {
          set('roomType', event.target.value as RoomType | '');
        }}
      >
        <option value="">Choose a type</option>
        {ROOM_TYPES.map((type) => (
          <option key={type} value={type}>
            {ROOM_TYPE_LABELS[type]}
          </option>
        ))}
      </SelectField>
      <TextField
        label="Opens at"
        required
        type="time"
        step={60}
        value={values.opensAt}
        disabled={disabled}
        hint="Library time. Opening hours never cross midnight."
        error={errors.opensAt}
        onChange={(event) => {
          set('opensAt', event.target.value);
        }}
      />
      <TextField
        label="Closes at"
        required
        type="time"
        step={60}
        value={values.closesAt}
        disabled={disabled}
        hint={
          mode === 'edit'
            ? 'New hours must still hold every reservation that hasn’t ended; the server refuses them otherwise.'
            : 'Library time, after the opening time.'
        }
        error={errors.closesAt}
        onChange={(event) => {
          set('closesAt', event.target.value);
        }}
      />
      <TextAreaField
        className={styles.full}
        label="Description"
        value={values.description}
        rows={4}
        disabled={disabled}
        hint={`Optional. Up to ${String(DESCRIPTION_MAX_LENGTH)} characters (${String(values.description.trim().length)} now); line breaks are fine.${
          mode === 'edit' ? ' Empty it to remove the description.' : ''
        }`}
        error={errors.description}
        onChange={(event) => {
          set('description', event.target.value);
        }}
      />
      <div className={styles.full}>
        <FieldGroup legend="Amenities">
          <div className={styles.checkRow}>
            {AMENITIES.map((amenity) => (
              <Checkbox
                key={amenity}
                label={AMENITY_LABELS[amenity]}
                checked={values.amenities.includes(amenity)}
                disabled={disabled}
                onChange={(event) => {
                  toggleAmenity(amenity, event.target.checked);
                }}
              />
            ))}
          </div>
        </FieldGroup>
        {errors.amenities !== undefined && <p className={styles.problemText}>{errors.amenities}</p>}
      </div>
      {mode === 'create' && (
        <div className={styles.full}>
          <FieldGroup legend="Status">
            <Checkbox
              label="Active: open to students at once"
              checked={values.active}
              disabled={disabled}
              onChange={(event) => {
                set('active', event.target.checked);
              }}
            />
          </FieldGroup>
          <p className={styles.hintText}>
            Leave it inactive to add the room’s seats first, then activate it from the room’s page.
          </p>
        </div>
      )}
    </div>
  );
}
