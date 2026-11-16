import { useEffect, useRef, type RefObject } from 'react';
import { useLocation } from 'react-router';

/**
 * Another page within the app starts at its top, with the focus on its content, so keyboard and
 * screen-reader users start there. Focusing alone would let the browser scroll the content's top under a
 * sticky header. Not on the first page shown, where the browser's own start (and the skip link) come first.
 */
export function usePageFocus(main: RefObject<HTMLElement | null>): void {
  const { pathname } = useLocation();
  const shownPath = useRef(pathname);
  useEffect(() => {
    if (shownPath.current !== pathname) {
      shownPath.current = pathname;
      window.scrollTo({ top: 0 });
      main.current?.focus({ preventScroll: true });
    }
  }, [pathname, main]);
}
