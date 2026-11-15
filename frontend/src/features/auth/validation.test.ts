import { describe, expect, it } from 'vitest';
import { utf8Length, validateLogin, validateRegistration } from './validation';

const valid = {
  fullName: 'Alex Morgan',
  email: 'alex@university.edu',
  password: 'long enough pass',
  confirmPassword: '',
};

describe('the sign-in form', () => {
  it('asks for both fields', () => {
    expect(validateLogin('', '')).toEqual({
      email: 'Enter your email address.',
      password: 'Enter your password.',
    });
    expect(validateLogin('alex@university.edu', 'secret')).toEqual({});
  });
});

describe('the registration form, with the backend’s rules', () => {
  it('accepts a valid form', () => {
    expect(validateRegistration({ ...valid, confirmPassword: valid.password })).toEqual({});
  });

  it('counts the password in UTF-8 bytes, as BCrypt does', () => {
    expect(utf8Length('é')).toBe(2);
    const sevenBytes = 'abcdef';
    expect(
      validateRegistration({ ...valid, password: sevenBytes, confirmPassword: sevenBytes }).password,
    ).toMatch(/at least 8/);
    const seventyFourBytes = 'é'.repeat(37);
    expect(
      validateRegistration({ ...valid, password: seventyFourBytes, confirmPassword: seventyFourBytes })
        .password,
    ).toMatch(/at most 72 bytes/);
  });

  it('wants the confirmation to match', () => {
    expect(validateRegistration({ ...valid, confirmPassword: 'something else' }).confirmPassword).toBe(
      'The passwords don’t match.',
    );
  });

  it('wants an email with a dotted domain, ASCII only', () => {
    const email = (value: string) =>
      validateRegistration({ ...valid, email: value, confirmPassword: valid.password }).email;
    expect(email('alex@localhost')).toMatch(/valid email/);
    expect(email('alëx@university.edu')).toMatch(/valid email/);
    expect(email('  Alex@University.EDU ')).toBeUndefined();
  });

  it('wants a name on one line, at most 100 characters', () => {
    const name = (value: string) =>
      validateRegistration({ ...valid, fullName: value, confirmPassword: valid.password }).fullName;
    expect(name('   ')).toBe('Enter your name.');
    expect(name('a'.repeat(101))).toMatch(/at most 100/);
    expect(name('Alex\tMorgan')).toMatch(/one line/);
  });
});
