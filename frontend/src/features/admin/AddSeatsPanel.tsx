import { useRef, useState, type SubmitEvent } from 'react';
import { MAX_NEW_SEATS, type AdminRoomDetails } from '../../api/admin';
import { isApiError } from '../../api/ApiError';
import { useAddSeats } from '../../api/adminQueries';
import { describeError, type ErrorDescription } from '../../api/errorMessages';
import { Button } from '../../components/ui/Button';
import { Alert } from '../../components/ui/feedback';
import { Checkbox, FieldGroup, SelectField, TextAreaField, TextField } from '../../components/ui/form';
import { useNotify } from '../../components/ui/notify';
import styles from '../../pages/admin/Admin.module.css';
import { checkBatch, generateLabels, parseLabels, rowProblem } from './seatLabels';

const PREVIEW_LIMIT = 60;

/** The next free single-letter row, after the rows the room's labels already use: A, then B, and so on. */
function nextRow(room: AdminRoomDetails): string {
  const rows = new Set(
    room.seats.map((seat) => /^[A-Z]/.exec(seat.label)?.[0]).filter((row) => row !== undefined),
  );
  const free = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ'.split('').find((letter) => !rows.has(letter));
  return free ?? '';
}

function listOf(labels: readonly string[], limit = 8): string {
  return labels.length <= limit
    ? labels.join(', ')
    : `${labels.slice(0, limit).join(', ')} and ${String(labels.length - limit)} more`;
}

/**
 * POST /api/v1/admin/rooms/{id}/seats: a numbered row or a list of labels, 1 to 200 seats at once, all or
 * none. What the server would refuse (a label it doesn't accept, a label listed twice, one the room already
 * uses, retired seats included, too many seats) is shown before anything is sent; the server checks again.
 */
export function AddSeatsPanel({
  room,
  onClose,
}: {
  readonly room: AdminRoomDetails;
  readonly onClose: () => void;
}) {
  const add = useAddSeats(room.id);
  const notify = useNotify();
  const [mode, setMode] = useState<'row' | 'list'>('row');
  const [prefix, setPrefix] = useState(() => nextRow(room));
  const [first, setFirst] = useState('1');
  const [last, setLast] = useState('10');
  const [digits, setDigits] = useState('1');
  const [list, setList] = useState('');
  const [power, setPower] = useState(false);
  const [nearWindow, setNearWindow] = useState(false);
  const [attempted, setAttempted] = useState(false);
  const [failure, setFailure] = useState<ErrorDescription | null>(null);
  const [serverProblems, setServerProblems] = useState<readonly string[]>([]);
  const submitting = useRef(false);

  const numbers = /^\d{1,6}$/.test(first.trim()) && /^\d{1,6}$/.test(last.trim());
  const spec = { prefix, from: Number(first.trim()), to: Number(last.trim()), digits: Number(digits) };
  const rowIssue =
    mode === 'row' ? (numbers ? rowProblem(spec) : 'Number the seats with whole numbers from 0 up.') : null;
  const labels = mode === 'row' ? (rowIssue === null ? generateLabels(spec) : []) : parseLabels(list);
  const check = checkBatch(labels, room.seats);
  const problems = [
    ...(rowIssue === null ? [] : [rowIssue]),
    ...(rowIssue === null && labels.length === 0 ? ['List at least one label.'] : []),
    ...(check.tooMany
      ? [`One request adds at most ${String(MAX_NEW_SEATS)} seats; this lists ${String(labels.length)}.`]
      : []),
    ...(check.invalid.length > 0
      ? [
          `Not valid labels: ${listOf(check.invalid.map((item) => item.label))}. Use letters and digits, with single hyphens between them, at most 10 characters.`,
        ]
      : []),
    ...(check.repeated.length > 0 ? [`Listed more than once: ${listOf(check.repeated)}.`] : []),
    ...(check.existing.length > 0
      ? [`Already used in this room, retired seats included: ${listOf(check.existing)}.`]
      : []),
  ];

  const submit = () => {
    if (submitting.current) {
      return;
    }
    setAttempted(true);
    setFailure(null);
    setServerProblems([]);
    if (problems.length > 0) {
      return;
    }
    submitting.current = true;
    add.mutate(
      labels.map((label) => ({ label, hasPowerOutlet: power, nearWindow })),
      {
        onSuccess: (created) => {
          notify({
            title: created.length === 1 ? '1 seat added' : `${String(created.length)} seats added`,
            message: `${listOf(created.map((seat) => seat.label))} ${created.length === 1 ? 'is' : 'are'} in service in ${room.code}.`,
          });
          onClose();
        },
        onError: (error) => {
          setFailure(describeError(error));
          if (isApiError(error)) {
            setServerProblems(
              error.fieldErrors.map((item) => {
                const index = /^seats\[(\d+)\]/.exec(item.field)?.[1];
                const label = index === undefined ? undefined : labels[Number(index)];
                return label === undefined ? `${item.field}: ${item.message}` : `${label}: ${item.message}`;
              }),
            );
          }
        },
        onSettled: () => {
          submitting.current = false;
        },
      },
    );
  };

  const count = `${String(labels.length)} new ${labels.length === 1 ? 'seat' : 'seats'}`;
  return (
    <form
      className={styles.panel}
      aria-labelledby="add-seats-heading"
      noValidate
      onSubmit={(event: SubmitEvent<HTMLFormElement>) => {
        event.preventDefault();
        submit();
      }}
    >
      <h3 id="add-seats-heading" className={styles.panelTitle}>
        Add seats to {room.code}
      </h3>
      <SelectField
        label="Name them"
        value={mode}
        onChange={(event) => {
          setMode(event.target.value === 'list' ? 'list' : 'row');
        }}
      >
        <option value="row">As a numbered row, such as A1 to A10</option>
        <option value="list">From a list of labels</option>
      </SelectField>
      {mode === 'row' ? (
        <div className={styles.inlineFields}>
          <TextField
            label="Prefix"
            value={prefix}
            autoComplete="off"
            spellCheck={false}
            hint="Before the number, such as A or PC."
            onChange={(event) => {
              setPrefix(event.target.value);
            }}
          />
          <TextField
            label="First number"
            type="number"
            inputMode="numeric"
            min={0}
            value={first}
            onChange={(event) => {
              setFirst(event.target.value);
            }}
          />
          <TextField
            label="Last number"
            type="number"
            inputMode="numeric"
            min={0}
            value={last}
            onChange={(event) => {
              setLast(event.target.value);
            }}
          />
          <SelectField
            label="Digits"
            value={digits}
            onChange={(event) => {
              setDigits(event.target.value);
            }}
          >
            <option value="1">As they are (A1)</option>
            <option value="2">At least two (A01)</option>
            <option value="3">At least three (A001)</option>
          </SelectField>
        </div>
      ) : (
        <TextAreaField
          label="Labels"
          rows={3}
          value={list}
          spellCheck={false}
          hint="Separate them with commas, spaces or line breaks, such as A1, A2, B1. They’re stored upper-case."
          onChange={(event) => {
            setList(event.target.value);
          }}
        />
      )}
      <FieldGroup legend="Every new seat has">
        <div className={styles.checkRow}>
          <Checkbox
            label="A power outlet"
            checked={power}
            onChange={(event) => {
              setPower(event.target.checked);
            }}
          />
          <Checkbox
            label="A place by a window"
            checked={nearWindow}
            onChange={(event) => {
              setNearWindow(event.target.checked);
            }}
          />
        </div>
      </FieldGroup>
      <div className={styles.stack}>
        <p>
          <strong>{count}</strong>
          {labels.length > 0 ? ':' : ''}
        </p>
        {labels.length > 0 && (
          <ul className={styles.previewLabels} aria-label="New seats">
            {labels.slice(0, PREVIEW_LIMIT).map((label, index) => (
              <li key={`${label}-${String(index)}`}>{label}</li>
            ))}
            {labels.length > PREVIEW_LIMIT && <li>and {labels.length - PREVIEW_LIMIT} more</li>}
          </ul>
        )}
        {problems.length > 0 &&
          (attempted ? (
            <Alert tone="danger" title="These seats can’t be added yet">
              <ul className={styles.problemList}>
                {problems.map((problem) => (
                  <li key={problem}>{problem}</li>
                ))}
              </ul>
            </Alert>
          ) : (
            <ul className={`${styles.problemList} ${styles.problemText}`}>
              {problems.map((problem) => (
                <li key={problem}>{problem}</li>
              ))}
            </ul>
          ))}
        {failure !== null && (
          <Alert tone="danger" title={failure.title}>
            {failure.message}
            {serverProblems.length > 0 && (
              <ul className={styles.problemList}>
                {serverProblems.map((problem) => (
                  <li key={problem}>{problem}</li>
                ))}
              </ul>
            )}
          </Alert>
        )}
      </div>
      <div className={styles.formActions} style={{ marginTop: 0 }}>
        <Button variant="secondary" onClick={onClose} disabled={add.isPending}>
          Cancel
        </Button>
        <Button type="submit" variant="primary" loading={add.isPending}>
          {labels.length > 0 ? `Add ${count}` : 'Add seats'}
        </Button>
      </div>
    </form>
  );
}
