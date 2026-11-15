import type { ReservationStatus } from '../../api/types';
import { Badge } from '../../components/ui/layout';
import { STATUS_META } from './status';

/** A status in words and colour; the words alone carry the meaning. */
export function StatusBadge({ status }: { readonly status: ReservationStatus }) {
  const meta = STATUS_META[status];
  return <Badge tone={meta.tone}>{meta.label}</Badge>;
}
