import type { FieldError } from './types';

/** Codes the app gives failures that never reached the server, or came back without a problem body. */
export const NETWORK_ERROR = 'NETWORK_ERROR';

const FALLBACK_CODES: Record<number, string> = {
  400: 'INVALID_REQUEST',
  401: 'AUTHENTICATION_REQUIRED',
  403: 'ACCESS_DENIED',
  404: 'RESOURCE_NOT_FOUND',
  409: 'RESOURCE_CONFLICT',
  503: 'TEMPORARILY_UNAVAILABLE',
};

/**
 * A failed API call: the HTTP status and the server's RFC 9457 problem details (its `code`, `detail` and
 * `fieldErrors`), or status 0 when the request never got an answer. Only fields the backend documents are
 * kept, each checked for its type, since a problem body comes from outside the app.
 */
export class ApiError extends Error {
  readonly status: number;
  readonly code: string;
  readonly detail: string | null;
  readonly fieldErrors: readonly FieldError[];
  readonly retryAfterSeconds: number | null;

  constructor(options: {
    status: number;
    code: string;
    detail?: string | null;
    fieldErrors?: readonly FieldError[];
    retryAfterSeconds?: number | null;
  }) {
    super(`${String(options.status)} ${options.code}`);
    this.name = 'ApiError';
    this.status = options.status;
    this.code = options.code;
    this.detail = options.detail ?? null;
    this.fieldErrors = options.fieldErrors ?? [];
    this.retryAfterSeconds = options.retryAfterSeconds ?? null;
  }

  static network(): ApiError {
    return new ApiError({ status: 0, code: NETWORK_ERROR });
  }

  static async fromResponse(response: Response): Promise<ApiError> {
    const problem = await readProblem(response);
    const code =
      typeof problem.code === 'string' && problem.code !== ''
        ? problem.code
        : (FALLBACK_CODES[response.status] ??
          (response.status >= 500 ? 'INTERNAL_SERVER_ERROR' : 'INVALID_REQUEST'));
    return new ApiError({
      status: response.status,
      code,
      detail: typeof problem.detail === 'string' ? problem.detail : null,
      fieldErrors: fieldErrorsOf(problem.fieldErrors),
      retryAfterSeconds: retryAfter(response.headers.get('Retry-After')),
    });
  }

  /** The server's message for one field of the request, if it reported one. */
  fieldError(field: string): string | undefined {
    return this.fieldErrors.find((error) => error.field === field)?.message;
  }
}

export function isApiError(error: unknown): error is ApiError {
  return error instanceof ApiError;
}

/**
 * Whether a change that failed this way may still have been made: no answer came (a network error), or the
 * server failed in a way that doesn't say (a 5xx other than 503, whose problem the backend sends only when
 * nothing was changed), such as the proxy's 504 after it gave up waiting. What a page shows may then be out
 * of date, so it's read again; the message never claims that nothing changed.
 */
export function outcomeUnknown(error: unknown): boolean {
  return isApiError(error) && (error.status === 0 || (error.status >= 500 && error.status !== 503));
}

async function readProblem(response: Response): Promise<Record<string, unknown>> {
  const type = response.headers.get('Content-Type') ?? '';
  if (!type.includes('json')) {
    return {};
  }
  try {
    const body: unknown = await response.json();
    return typeof body === 'object' && body !== null ? (body as Record<string, unknown>) : {};
  } catch {
    return {};
  }
}

function fieldErrorsOf(value: unknown): FieldError[] {
  if (!Array.isArray(value)) {
    return [];
  }
  return value.flatMap((item: unknown) => {
    if (typeof item !== 'object' || item === null) {
      return [];
    }
    const { field, message } = item as Record<string, unknown>;
    return typeof field === 'string' && typeof message === 'string' ? [{ field, message }] : [];
  });
}

function retryAfter(header: string | null): number | null {
  if (header === null || !/^\d+$/.test(header.trim())) {
    return null;
  }
  return Number(header.trim());
}
