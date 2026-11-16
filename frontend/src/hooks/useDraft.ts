import { useState } from 'react';

/**
 * A number field's text while it's being typed, and the URL value it was typed against: when the URL
 * changes elsewhere ("Clear", the back button), the field shows the URL's value again. No remount, so
 * focus stays where it is.
 */
export function useDraft(urlValue: number | undefined): [string, (text: string) => void] {
  const fromUrl = urlValue === undefined ? '' : String(urlValue);
  const [draft, setDraft] = useState({ text: fromUrl, against: fromUrl });
  return [
    draft.against === fromUrl ? draft.text : fromUrl,
    (text: string) => {
      setDraft({ text, against: fromUrl });
    },
  ];
}
