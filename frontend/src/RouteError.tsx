import { Link } from 'react-router';
import { useDocumentTitle } from './hooks/useDocumentTitle';
import styles from './RouteError.module.css';

/**
 * Shown instead of a page that failed to render: a plain apology and a way on. Never the error itself,
 * which can carry internal details such as a stack trace.
 */
export function RouteError() {
  useDocumentTitle('Something went wrong');
  return (
    <main className={styles.page}>
      <div className={styles.panel}>
        <h1>Something went wrong</h1>
        <p>This page couldn’t be shown. Go back to the start, or reload the page to try again.</p>
        <p>
          <Link to="/">Back to the start</Link>
        </p>
      </div>
    </main>
  );
}
