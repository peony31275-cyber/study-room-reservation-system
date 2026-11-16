import type { ReactNode } from 'react';
import type { RouteObject } from 'react-router';
import { AppRoutes } from './AppRoutes';
import { RouteError } from './RouteError';

/**
 * The route tree for a data router (createBrowserRouter, or createMemoryRouter in tests): the app's own
 * routes are declared in AppRoutes, under one catch-all route that adds the error page. A data router is
 * what lets a form with unsaved changes hold back a navigation (useBlocker).
 */
export function appRouteObjects(extra?: ReactNode): RouteObject[] {
  return [
    {
      path: '*',
      element: (
        <>
          <AppRoutes />
          {extra}
        </>
      ),
      errorElement: <RouteError />,
    },
  ];
}
