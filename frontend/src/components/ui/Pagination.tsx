import { Button } from './Button';
import { Icon } from './Icon';
import styles from './Pagination.module.css';

interface PaginationProps {
  /** The current page, from 0, as the backend counts. */
  readonly page: number;
  readonly totalPages: number;
  readonly onPageChange: (page: number) => void;
  readonly label?: string;
}

/** The page numbers around the current one: at most five. */
function pageWindow(page: number, totalPages: number): number[] {
  const first = Math.max(0, Math.min(page - 2, totalPages - 5));
  const last = Math.min(totalPages - 1, first + 4);
  return Array.from({ length: last - first + 1 }, (_, index) => first + index);
}

export function Pagination({ page, totalPages, onPageChange, label = 'Pages' }: PaginationProps) {
  if (totalPages <= 1) {
    return null;
  }
  return (
    <nav className={styles.pagination} aria-label={label}>
      <Button
        variant="secondary"
        size="sm"
        icon={<Icon name="chevronLeft" size={16} />}
        disabled={page <= 0}
        onClick={() => {
          onPageChange(page - 1);
        }}
      >
        Previous
      </Button>
      <ol className={styles.pages}>
        {pageWindow(page, totalPages).map((number) => (
          <li key={number}>
            <button
              type="button"
              className={number === page ? `${styles.page} ${styles.current}` : styles.page}
              aria-current={number === page ? 'page' : undefined}
              aria-label={`Page ${String(number + 1)}`}
              onClick={() => {
                onPageChange(number);
              }}
            >
              {number + 1}
            </button>
          </li>
        ))}
      </ol>
      <Button
        variant="secondary"
        size="sm"
        disabled={page >= totalPages - 1}
        onClick={() => {
          onPageChange(page + 1);
        }}
      >
        Next
        <Icon name="chevronRight" size={16} />
      </Button>
      <p className="visually-hidden" aria-live="polite">
        Page {page + 1} of {totalPages}
      </p>
    </nav>
  );
}
