/// <reference types="vite/client" />

interface ImportMetaEnv {
  readonly VITE_API_BASE_URL?: string;
  readonly VITE_LIBRARY_TIME_ZONE?: string;
  readonly VITE_BOOKING_SLOT_MINUTES?: string;
  readonly VITE_BOOKING_MAX_DURATION_MINUTES?: string;
  readonly VITE_BOOKING_HORIZON_DAYS?: string;
  readonly VITE_BOOKING_MAX_ACTIVE_RESERVATIONS?: string;
  readonly VITE_BOOKING_CANCELLATION_CUTOFF_MINUTES?: string;
  readonly VITE_CHECK_IN_OPENS_BEFORE_MINUTES?: string;
  readonly VITE_CHECK_IN_CLOSES_AFTER_MINUTES?: string;
}

interface ImportMeta {
  readonly env: ImportMetaEnv;
}
