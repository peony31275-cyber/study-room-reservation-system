import styles from './feedback.module.css';

/** A spinner, decorative: whatever shows it says in text what's loading. */
export function Spinner({ size = 20 }: { readonly size?: number }) {
  return <span className={styles.spinner} style={{ width: size, height: size }} aria-hidden="true" />;
}
