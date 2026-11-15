import { ButtonLink } from '../components/ui/Button';
import { EmptyState } from '../components/ui/feedback';
import { PageHeader } from '../components/ui/layout';
import { useDocumentTitle } from '../hooks/useDocumentTitle';

export function NotFoundPage() {
  useDocumentTitle('Page not found');
  return (
    <>
      <PageHeader title="Page not found" />
      <EmptyState
        icon="search"
        title="There’s no page at this address"
        action={
          <ButtonLink to="/" variant="primary">
            Go to the dashboard
          </ButtonLink>
        }
      >
        Check the address, or use the navigation above.
      </EmptyState>
    </>
  );
}
