import { MAX_NEW_SEATS, type AdminSeat } from '../../api/admin';

/**
 * Seat labels as the backend has them (RoomInputRules.LABEL_*): 1 to 10 letters and digits, with single
 * hyphens between them, stored trimmed and upper-case, unique within the room with retired seats included.
 * A batch of new seats is 1 to 200 seats with distinct labels (CreateSeatsRequest).
 */
export const LABEL_MAX_LENGTH = 10;
const IDENTIFIER = /^[A-Za-z0-9]+(-[A-Za-z0-9]+)*$/;

export function normalizeLabel(label: string): string {
  return label.trim().toUpperCase();
}

/** What's wrong with a label, or null. */
export function labelProblem(label: string): string | null {
  const value = label.trim();
  if (value === '') {
    return 'Enter a label.';
  }
  if (value.length > LABEL_MAX_LENGTH) {
    return `Use at most ${String(LABEL_MAX_LENGTH)} characters.`;
  }
  if (!IDENTIFIER.test(value)) {
    return 'Use letters and digits, with single hyphens between them (such as A12).';
  }
  return null;
}

/** Labels typed as a list: separated by commas, semicolons, spaces or line breaks. */
export function parseLabels(text: string): string[] {
  return text
    .split(/[\s,;]+/)
    .map(normalizeLabel)
    .filter((label) => label !== '');
}

export interface RowSpec {
  /** Letters, digits or hyphens before the number, such as "A" or "PC". */
  readonly prefix: string;
  readonly from: number;
  readonly to: number;
  /** Pad the numbers to this many digits: 2 gives PC01. */
  readonly digits: number;
}

/** What's wrong with a row to generate, or null. */
export function rowProblem(spec: RowSpec): string | null {
  if (!Number.isInteger(spec.from) || !Number.isInteger(spec.to) || spec.from < 0 || spec.to < 0) {
    return 'Number the seats with whole numbers from 0 up.';
  }
  if (spec.to < spec.from) {
    return 'The last number must not be smaller than the first.';
  }
  if (spec.to - spec.from + 1 > MAX_NEW_SEATS) {
    return `One request adds at most ${String(MAX_NEW_SEATS)} seats.`;
  }
  return null;
}

/** A row of labels: "A", 1 to 5 → A1 … A5; "PC", 1 to 14 with 2 digits → PC01 … PC14. */
export function generateLabels(spec: RowSpec): string[] {
  if (rowProblem(spec) !== null) {
    return [];
  }
  const prefix = normalizeLabel(spec.prefix);
  return Array.from(
    { length: spec.to - spec.from + 1 },
    (_, index) => `${prefix}${String(spec.from + index).padStart(spec.digits, '0')}`,
  );
}

export interface BatchCheck {
  /** The labels to create, normalized, in the order given. */
  readonly labels: readonly string[];
  readonly invalid: readonly { readonly label: string; readonly problem: string }[];
  /** Listed more than once in the batch. */
  readonly repeated: readonly string[];
  /** Already used in the room, by a seat in service or a retired one. */
  readonly existing: readonly string[];
  readonly tooMany: boolean;
}

/** Everything the backend would refuse about a batch, found before it's sent. */
export function checkBatch(labels: readonly string[], seats: readonly AdminSeat[]): BatchCheck {
  const normalized = labels.map(normalizeLabel);
  const taken = new Set(seats.map((seat) => seat.label));
  const seen = new Set<string>();
  const repeated = new Set<string>();
  for (const label of normalized) {
    if (seen.has(label)) {
      repeated.add(label);
    }
    seen.add(label);
  }
  return {
    labels: normalized,
    invalid: normalized.flatMap((label) => {
      const problem = labelProblem(label);
      return problem === null ? [] : [{ label, problem }];
    }),
    repeated: [...repeated],
    existing: [...seen].filter((label) => taken.has(label)),
    tooMany: normalized.length > MAX_NEW_SEATS,
  };
}

export function batchIsValid(check: BatchCheck): boolean {
  return (
    check.labels.length > 0 &&
    check.invalid.length === 0 &&
    check.repeated.length === 0 &&
    check.existing.length === 0 &&
    !check.tooMany
  );
}
