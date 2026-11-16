import type { ReactNode } from 'react';
import type { Blocker } from 'react-router';
import { ConfirmDialog } from '../../components/ui/ConfirmDialog';

/** Asks before leaving a form with unsaved changes; staying is the safe, focused choice. */
export function LeaveDialog({
  blocker,
  children,
}: {
  readonly blocker: Blocker;
  readonly children: ReactNode;
}) {
  return (
    <ConfirmDialog
      open={blocker.state === 'blocked'}
      title="Leave without saving?"
      confirmLabel="Leave without saving"
      cancelLabel="Stay on this page"
      tone="danger"
      onConfirm={() => {
        blocker.proceed?.();
      }}
      onCancel={() => {
        blocker.reset?.();
      }}
    >
      <p>{children}</p>
    </ConfirmDialog>
  );
}
