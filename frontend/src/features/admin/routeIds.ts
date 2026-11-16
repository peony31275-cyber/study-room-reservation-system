/**
 * An id from the page's URL, or null for anything that can't be one: the URL is typed by people, so it's
 * checked before it reaches a request.
 */
export function idFromParam(value: string | undefined): number | null {
  if (value === undefined || !/^\d{1,15}$/.test(value)) {
    return null;
  }
  const id = Number(value);
  return id > 0 ? id : null;
}
