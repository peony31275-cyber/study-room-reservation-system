import { useEffect, type RefObject } from 'react';

/**
 * Brings an element into view and gives it the focus whenever `key` becomes something new: a message that
 * appears at the top of a long form (an error summary, a conflict) is seen and read, even though the button
 * that caused it is at the bottom. The element needs tabIndex={-1}.
 */
export function useRevealWhen(ref: RefObject<HTMLElement | null>, key: unknown): void {
  useEffect(() => {
    if (key === null || key === undefined || key === false) {
      return;
    }
    const element = ref.current;
    if (element === null) {
      return;
    }
    element.scrollIntoView({ block: 'center' });
    element.focus({ preventScroll: true });
  }, [ref, key]);
}
