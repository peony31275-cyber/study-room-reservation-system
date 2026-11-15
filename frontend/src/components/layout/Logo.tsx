/** The app's mark: a library door. Decorative; the name next to it says what it is. */
export function Logo({ size = 32 }: { readonly size?: number }) {
  return (
    <svg width={size} height={size} viewBox="0 0 32 32" aria-hidden="true" focusable="false">
      <rect width="32" height="32" rx="7" fill="#13294b" />
      <path
        d="M8 22V12.5L16 8l8 4.5V22"
        fill="none"
        stroke="#2dd4bf"
        strokeWidth="2.4"
        strokeLinejoin="round"
      />
      <path d="M12 22v-5h8v5" fill="none" stroke="#ffffff" strokeWidth="2.4" strokeLinejoin="round" />
    </svg>
  );
}
