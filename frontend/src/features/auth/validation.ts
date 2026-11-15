/**
 * The sign-in and registration forms' own checks: the backend's rules (RegistrationRequest, PasswordPolicy,
 * LoginRequest), checked before sending so mistakes show at once. The server checks again, and its
 * field errors are shown the same way.
 */

export type FieldErrors<K extends string> = Partial<Record<K, string>>;

const CONTROL_CHARACTERS = /\p{Cc}/u;
// The backend's shape: no spaces, one "@", a domain with a dot; ASCII only.
const EMAIL_SHAPE = /^[\x21-\x3F\x41-\x7E]+@[a-z0-9-]+(\.[a-z0-9-]+)+$/;
const MAX_EMAIL_LENGTH = 254;
const MIN_PASSWORD_BYTES = 8;
const MAX_PASSWORD_BYTES = 72;
const MAX_LOGIN_PASSWORD_LENGTH = 128;
const MAX_NAME_LENGTH = 100;

/** Passwords are limited in UTF-8 bytes (BCrypt's limit), not characters: "é" is two. */
export function utf8Length(text: string): number {
  return new TextEncoder().encode(text).length;
}

export function validateLogin(email: string, password: string): FieldErrors<'email' | 'password'> {
  const errors: FieldErrors<'email' | 'password'> = {};
  if (email.trim() === '') {
    errors.email = 'Enter your email address.';
  } else if (email.trim().length > MAX_EMAIL_LENGTH) {
    errors.email = `An email address has at most ${String(MAX_EMAIL_LENGTH)} characters.`;
  }
  if (password === '') {
    errors.password = 'Enter your password.';
  } else if (password.length > MAX_LOGIN_PASSWORD_LENGTH) {
    errors.password = 'This password is too long.';
  }
  return errors;
}

export interface RegistrationForm {
  readonly fullName: string;
  readonly email: string;
  readonly password: string;
  readonly confirmPassword: string;
}

export function validateRegistration(form: RegistrationForm): FieldErrors<keyof RegistrationForm> {
  const errors: FieldErrors<keyof RegistrationForm> = {};
  const name = form.fullName.trim();
  if (name === '') {
    errors.fullName = 'Enter your name.';
  } else if (name.length > MAX_NAME_LENGTH) {
    errors.fullName = `Your name can have at most ${String(MAX_NAME_LENGTH)} characters.`;
  } else if (CONTROL_CHARACTERS.test(name)) {
    errors.fullName = 'Your name must be on one line, without tabs.';
  }

  const email = form.email.trim().toLowerCase();
  if (email === '') {
    errors.email = 'Enter your email address.';
  } else if (email.length > MAX_EMAIL_LENGTH) {
    errors.email = `An email address has at most ${String(MAX_EMAIL_LENGTH)} characters.`;
  } else if (!EMAIL_SHAPE.test(email)) {
    errors.email = 'Enter a valid email address, such as name@university.edu.';
  }

  const bytes = utf8Length(form.password);
  if (form.password === '') {
    errors.password = 'Choose a password.';
  } else if (bytes < MIN_PASSWORD_BYTES) {
    errors.password = `Use at least ${String(MIN_PASSWORD_BYTES)} characters.`;
  } else if (bytes > MAX_PASSWORD_BYTES) {
    errors.password = `Use at most ${String(MAX_PASSWORD_BYTES)} bytes (accented letters and symbols count as 2 to 4).`;
  } else if (CONTROL_CHARACTERS.test(form.password)) {
    errors.password = 'The password can’t contain control characters, such as tabs or line breaks.';
  }

  if (form.confirmPassword !== form.password) {
    errors.confirmPassword = 'The passwords don’t match.';
  }
  return errors;
}

export function hasErrors(errors: Record<string, string | undefined>): boolean {
  return Object.values(errors).some((message) => message !== undefined);
}
