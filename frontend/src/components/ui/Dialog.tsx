import {
  useEffect,
  useEffectEvent,
  useId,
  useRef,
  type ReactNode,
  type RefObject,
  type SubmitEvent,
} from 'react';
import { createPortal } from 'react-dom';
import styles from './ConfirmDialog.module.css';

interface DialogProps {
  readonly open: boolean;
  readonly title: string;
  readonly children: ReactNode;
  /** The buttons, at the bottom. */
  readonly footer: ReactNode;
  /** Escape, or the cancel button: close without doing anything. */
  readonly onClose: () => void;
  /** False while the dialog's action is under way: Escape doesn't close it then. */
  readonly closable?: boolean;
  /** What gets the focus when the dialog opens (the first control otherwise). */
  readonly initialFocus?: RefObject<HTMLElement | null>;
  /** Given: the body and footer are a form, and a submit button (or Enter in a field) calls this. */
  readonly onSubmit?: () => void;
  /** Whether the body is read as the dialog's description (short confirmations; not long forms). */
  readonly describe?: boolean;
  readonly wide?: boolean;
}

const FOCUSABLE =
  'button:not([disabled]), [href], input:not([disabled]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])';

/**
 * A modal dialog. Focus moves into it, stays in it (Tab wraps around), and goes back to where it was when
 * it closes; Escape closes it. Everything behind it is inert for assistive technology (aria-modal).
 */
export function Dialog({
  open,
  title,
  children,
  footer,
  onClose,
  closable = true,
  initialFocus,
  onSubmit,
  describe = true,
  wide = false,
}: DialogProps) {
  const titleId = useId();
  const bodyId = useId();
  const dialogRef = useRef<HTMLDivElement>(null);

  const onKeyDown = useEffectEvent((event: KeyboardEvent) => {
    if (event.key === 'Escape' && closable) {
      event.preventDefault();
      onClose();
      return;
    }
    if (event.key !== 'Tab' || dialogRef.current === null) {
      return;
    }
    const focusable = Array.from(dialogRef.current.querySelectorAll<HTMLElement>(FOCUSABLE));
    const first = focusable[0];
    const last = focusable[focusable.length - 1];
    if (first === undefined || last === undefined) {
      event.preventDefault();
      return;
    }
    if (event.shiftKey && document.activeElement === first) {
      event.preventDefault();
      last.focus();
    } else if (!event.shiftKey && document.activeElement === last) {
      event.preventDefault();
      first.focus();
    }
  });

  const focusFirst = useEffectEvent(() => {
    const target = initialFocus?.current ?? dialogRef.current?.querySelector<HTMLElement>(FOCUSABLE) ?? null;
    target?.focus();
  });

  useEffect(() => {
    if (!open) {
      return undefined;
    }
    const previous = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    focusFirst();
    const listener = (event: KeyboardEvent) => {
      onKeyDown(event);
    };
    document.addEventListener('keydown', listener);
    return () => {
      document.removeEventListener('keydown', listener);
      previous?.focus();
    };
  }, [open]);

  if (!open) {
    return null;
  }
  const content = (
    <>
      <div id={bodyId} className={styles.body}>
        {children}
      </div>
      <div className={styles.actions}>{footer}</div>
    </>
  );
  return createPortal(
    <div className={styles.backdrop}>
      <div
        ref={dialogRef}
        className={wide ? `${styles.dialog} ${styles.wide}` : styles.dialog}
        role="dialog"
        aria-modal="true"
        aria-labelledby={titleId}
        aria-describedby={describe ? bodyId : undefined}
      >
        <h2 id={titleId} className={styles.title}>
          {title}
        </h2>
        {onSubmit === undefined ? (
          content
        ) : (
          <form
            noValidate
            onSubmit={(event: SubmitEvent<HTMLFormElement>) => {
              event.preventDefault();
              onSubmit();
            }}
          >
            {content}
          </form>
        )}
      </div>
    </div>,
    document.body,
  );
}
