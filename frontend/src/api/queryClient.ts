import { QueryClient } from '@tanstack/react-query';
import { isApiError } from './ApiError';

/**
 * Server state's defaults. A read is retried once when it got no answer or a 503 (both transient); never
 * on a 4xx, which another try wouldn't change. A change (booking, cancellation, check-in) is never retried
 * by itself: the student decides, so nothing is booked twice by accident.
 */
export function createQueryClient(): QueryClient {
  return new QueryClient({
    defaultOptions: {
      queries: {
        staleTime: 30_000,
        refetchOnWindowFocus: false,
        retry: (failures, error) =>
          failures < 1 && isApiError(error) && (error.status === 0 || error.status === 503),
      },
      mutations: { retry: false },
    },
  });
}
