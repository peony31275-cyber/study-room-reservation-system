import { Link } from 'react-router';
import styles from './Breadcrumbs.module.css';
import { Icon } from './Icon';

export interface Crumb {
  readonly label: string;
  /** Where it leads; the last crumb is the current page, without a link. */
  readonly to?: string;
}

/** Where the page sits: links back up the hierarchy, the current page last (aria-current). */
export function Breadcrumbs({ items }: { readonly items: readonly Crumb[] }) {
  return (
    <nav aria-label="Breadcrumb" className={styles.breadcrumbs}>
      <ol>
        {items.map((item, index) => {
          const last = index === items.length - 1;
          return (
            <li key={`${item.label}-${String(index)}`}>
              {index > 0 && <Icon name="chevronRight" size={14} className={styles.separator} />}
              {last || item.to === undefined ? (
                <span aria-current={last ? 'page' : undefined}>{item.label}</span>
              ) : (
                <Link to={item.to}>{item.label}</Link>
              )}
            </li>
          );
        })}
      </ol>
    </nav>
  );
}
