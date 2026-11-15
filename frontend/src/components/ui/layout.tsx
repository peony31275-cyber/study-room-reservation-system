import type { HTMLAttributes, ReactNode } from 'react';
import styles from './layout.module.css';

interface CardProps extends HTMLAttributes<HTMLElement> {
  readonly as?: 'section' | 'div' | 'article';
  readonly padded?: boolean;
}

/** A white panel: the app's basic building block. */
export function Card({ as: Element = 'div', padded = true, className, children, ...rest }: CardProps) {
  return (
    <Element className={[styles.card, padded ? styles.padded : '', className ?? ''].join(' ')} {...rest}>
      {children}
    </Element>
  );
}

interface CardHeaderProps {
  readonly title: ReactNode;
  readonly titleId?: string;
  readonly description?: ReactNode;
  readonly actions?: ReactNode;
  readonly level?: 2 | 3;
}

export function CardHeader({ title, titleId, description, actions, level = 2 }: CardHeaderProps) {
  const Heading = level === 2 ? 'h2' : 'h3';
  return (
    <div className={styles.cardHeader}>
      <div>
        <Heading id={titleId} className={styles.cardTitle}>
          {title}
        </Heading>
        {description !== undefined && <p className={styles.cardDescription}>{description}</p>}
      </div>
      {actions !== undefined && <div className={styles.cardActions}>{actions}</div>}
    </div>
  );
}

interface PageHeaderProps {
  readonly title: ReactNode;
  readonly eyebrow?: ReactNode;
  readonly description?: ReactNode;
  readonly actions?: ReactNode;
}

/** The page's title (its one h1), with an optional line above it and actions beside it. */
export function PageHeader({ title, eyebrow, description, actions }: PageHeaderProps) {
  return (
    <header className={styles.pageHeader}>
      <div className={styles.pageHeaderText}>
        {eyebrow !== undefined && <div className={styles.eyebrow}>{eyebrow}</div>}
        <h1>{title}</h1>
        {description !== undefined && <p className={styles.pageDescription}>{description}</p>}
      </div>
      {actions !== undefined && <div className={styles.pageActions}>{actions}</div>}
    </header>
  );
}

export type BadgeTone = 'neutral' | 'navy' | 'teal' | 'green' | 'amber' | 'red' | 'blue';

export function Badge({
  tone = 'neutral',
  children,
}: {
  readonly tone?: BadgeTone;
  readonly children: ReactNode;
}) {
  return <span className={`${styles.badge} ${styles[`badge-${tone}`] ?? ''}`}>{children}</span>;
}
