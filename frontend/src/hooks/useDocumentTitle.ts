import { useEffect } from 'react';

/** Each page names itself in the browser tab (and to screen readers announcing the page change). */
export function useDocumentTitle(title: string): void {
  useEffect(() => {
    document.title = `${title} · Study Rooms`;
  }, [title]);
}
