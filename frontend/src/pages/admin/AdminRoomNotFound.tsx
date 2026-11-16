import { Breadcrumbs } from '../../components/ui/Breadcrumbs';
import { ButtonLink } from '../../components/ui/Button';
import { EmptyState } from '../../components/ui/feedback';
import { PageHeader } from '../../components/ui/layout';
import { useDocumentTitle } from '../../hooks/useDocumentTitle';

export function AdminRoomNotFound() {
  useDocumentTitle('Room not found · Administration');
  return (
    <>
      <PageHeader
        eyebrow={
          <Breadcrumbs
            items={[
              { label: 'Administration', to: '/admin' },
              { label: 'Rooms', to: '/admin/rooms' },
              { label: 'Not found' },
            ]}
          />
        }
        title="Room not found"
      />
      <EmptyState
        icon="door"
        title="No room has this address"
        action={
          <ButtonLink to="/admin/rooms" variant="primary">
            All rooms
          </ButtonLink>
        }
      >
        Rooms are never deleted, so the link is probably mistyped.
      </EmptyState>
    </>
  );
}

/** An address under /admin that leads nowhere. */
export function AdminNotFoundPage() {
  useDocumentTitle('Page not found · Administration');
  return (
    <>
      <PageHeader
        eyebrow={<Breadcrumbs items={[{ label: 'Administration', to: '/admin' }]} />}
        title="Page not found"
      />
      <EmptyState
        icon="search"
        title="There’s no admin page at this address"
        action={
          <ButtonLink to="/admin" variant="primary">
            Go to the overview
          </ButtonLink>
        }
      >
        Use the navigation to find rooms and reservations.
      </EmptyState>
    </>
  );
}
