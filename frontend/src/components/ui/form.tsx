import {
  useId,
  type InputHTMLAttributes,
  type ReactNode,
  type SelectHTMLAttributes,
  type TextareaHTMLAttributes,
} from 'react';
import styles from './form.module.css';
import { Icon } from './Icon';

interface FieldText {
  readonly label: ReactNode;
  readonly hint?: ReactNode;
  /** Shown under the field, and announced with it. */
  readonly error?: string | undefined;
}

function describedBy(id: string, hint: unknown, error: unknown): string | undefined {
  const ids = [hint === undefined ? '' : `${id}-hint`, error === undefined ? '' : `${id}-error`].filter(
    (value) => value !== '',
  );
  return ids.length === 0 ? undefined : ids.join(' ');
}

function FieldMessages({ id, hint, error }: { id: string; hint?: ReactNode; error?: string | undefined }) {
  return (
    <>
      {hint !== undefined && (
        <p id={`${id}-hint`} className={styles.hint}>
          {hint}
        </p>
      )}
      {error !== undefined && (
        <p id={`${id}-error`} className={styles.error}>
          <Icon name="alert" size={14} />
          <span>{error}</span>
        </p>
      )}
    </>
  );
}

type TextFieldProps = FieldText & Omit<InputHTMLAttributes<HTMLInputElement>, 'children'>;

export function TextField({ label, hint, error, id, className, required, ...input }: TextFieldProps) {
  const generated = useId();
  const fieldId = id ?? generated;
  return (
    <div className={[styles.field, className ?? ''].join(' ')}>
      <label htmlFor={fieldId} className={styles.label}>
        {label}
        {required === true && <span className={styles.required}> (required)</span>}
      </label>
      <input
        id={fieldId}
        className={styles.input}
        required={required}
        aria-invalid={error === undefined ? undefined : true}
        aria-describedby={describedBy(fieldId, hint, error)}
        {...input}
      />
      <FieldMessages id={fieldId} hint={hint} error={error} />
    </div>
  );
}

type TextAreaFieldProps = FieldText & Omit<TextareaHTMLAttributes<HTMLTextAreaElement>, 'children'>;

export function TextAreaField({
  label,
  hint,
  error,
  id,
  className,
  required,
  ...textarea
}: TextAreaFieldProps) {
  const generated = useId();
  const fieldId = id ?? generated;
  return (
    <div className={[styles.field, className ?? ''].join(' ')}>
      <label htmlFor={fieldId} className={styles.label}>
        {label}
        {required === true && <span className={styles.required}> (required)</span>}
      </label>
      <textarea
        id={fieldId}
        className={`${styles.input} ${styles.textarea}`}
        required={required}
        aria-invalid={error === undefined ? undefined : true}
        aria-describedby={describedBy(fieldId, hint, error)}
        {...textarea}
      />
      <FieldMessages id={fieldId} hint={hint} error={error} />
    </div>
  );
}

type SelectFieldProps = FieldText & SelectHTMLAttributes<HTMLSelectElement>;

export function SelectField({ label, hint, error, id, className, children, ...select }: SelectFieldProps) {
  const generated = useId();
  const fieldId = id ?? generated;
  return (
    <div className={[styles.field, className ?? ''].join(' ')}>
      <label htmlFor={fieldId} className={styles.label}>
        {label}
      </label>
      <select
        id={fieldId}
        className={styles.select}
        aria-invalid={error === undefined ? undefined : true}
        aria-describedby={describedBy(fieldId, hint, error)}
        {...select}
      >
        {children}
      </select>
      <FieldMessages id={fieldId} hint={hint} error={error} />
    </div>
  );
}

type CheckboxProps = { readonly label: ReactNode } & Omit<InputHTMLAttributes<HTMLInputElement>, 'type'>;

export function Checkbox({ label, className, ...input }: CheckboxProps) {
  return (
    <label className={[styles.checkbox, className ?? ''].join(' ')}>
      <input type="checkbox" {...input} />
      <span>{label}</span>
    </label>
  );
}

/** A group of related controls, named by its legend. */
export function FieldGroup({
  legend,
  children,
}: {
  readonly legend: ReactNode;
  readonly children: ReactNode;
}) {
  return (
    <fieldset className={styles.group}>
      <legend className={styles.label}>{legend}</legend>
      {children}
    </fieldset>
  );
}
