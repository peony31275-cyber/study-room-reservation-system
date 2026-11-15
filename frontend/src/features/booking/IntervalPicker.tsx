import { SelectField } from '../../components/ui/form';
import styles from './booking.module.css';

export interface Option<T extends string | number> {
  readonly value: T;
  readonly label: string;
  readonly disabled?: boolean;
}

interface IntervalPickerProps {
  readonly dateOptions: readonly Option<string>[];
  readonly startOptions: readonly Option<string>[];
  readonly durationOptions: readonly Option<number>[];
  readonly date: string;
  readonly start: string;
  readonly duration: number;
  readonly onDateChange: (date: string) => void;
  readonly onStartChange: (start: string) => void;
  readonly onDurationChange: (minutes: number) => void;
  /** "Library time, Pacific (PST)": every time here is in the library's time zone. */
  readonly zoneNote: string;
}

/** Date, start and length: only the choices the booking rules allow, all in the library's time zone. */
export function IntervalPicker(props: IntervalPickerProps) {
  const noTimesLeft = props.startOptions.length === 0;
  return (
    <fieldset className={styles.picker}>
      <legend className={styles.pickerLegend}>When</legend>
      <div className={styles.pickerFields}>
        <SelectField
          label="Date"
          value={props.date}
          onChange={(event) => {
            props.onDateChange(event.target.value);
          }}
        >
          {props.dateOptions.map((option) => (
            <option key={option.value} value={option.value} disabled={option.disabled}>
              {option.label}
            </option>
          ))}
        </SelectField>
        <SelectField
          label="Start"
          value={noTimesLeft ? '' : props.start}
          disabled={noTimesLeft}
          onChange={(event) => {
            props.onStartChange(event.target.value);
          }}
        >
          {noTimesLeft && <option value="">No times left</option>}
          {props.startOptions.map((option) => (
            <option key={option.value} value={option.value}>
              {option.label}
            </option>
          ))}
        </SelectField>
        <SelectField
          label="Length"
          value={String(props.duration)}
          disabled={noTimesLeft}
          onChange={(event) => {
            props.onDurationChange(Number(event.target.value));
          }}
        >
          {props.durationOptions.map((option) => (
            <option key={option.value} value={String(option.value)} disabled={option.disabled}>
              {option.label}
            </option>
          ))}
        </SelectField>
      </div>
      <p className={styles.pickerNote}>{props.zoneNote}</p>
    </fieldset>
  );
}
