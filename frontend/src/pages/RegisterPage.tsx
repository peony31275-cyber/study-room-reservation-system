import { useState, type SubmitEvent } from 'react';
import { Link, useNavigate } from 'react-router';
import { isApiError } from '../api/ApiError';
import { register } from '../api/auth';
import { describeError, type ErrorDescription } from '../api/errorMessages';
import { useAuth } from '../auth/authContext';
import type { LoginRedirectState } from '../auth/routeGuards';
import { AuthLayout } from '../components/layout/AuthLayout';
import { Button } from '../components/ui/Button';
import { Alert } from '../components/ui/feedback';
import { TextField } from '../components/ui/form';
import {
  hasErrors,
  validateRegistration,
  type FieldErrors,
  type RegistrationForm,
} from '../features/auth/validation';
import { useDocumentTitle } from '../hooks/useDocumentTitle';
import styles from './AuthPages.module.css';

type Field = keyof RegistrationForm;

/**
 * Registration against POST /api/v1/auth/register, which creates a student account without signing in;
 * then the usual sign-in. If the account was created but signing in fails, the student is sent to the
 * sign-in page, told the account exists.
 */
export function RegisterPage() {
  useDocumentTitle('Create an account');
  const { signIn } = useAuth();
  const navigate = useNavigate();
  const [form, setForm] = useState<RegistrationForm>({
    fullName: '',
    email: '',
    password: '',
    confirmPassword: '',
  });
  const [errors, setErrors] = useState<FieldErrors<Field>>({});
  const [failure, setFailure] = useState<ErrorDescription | null>(null);
  const [duplicate, setDuplicate] = useState(false);
  const [pending, setPending] = useState(false);

  const change = (field: Field) => (event: { target: { value: string } }) => {
    setForm((current) => ({ ...current, [field]: event.target.value }));
  };

  const submit = async (event: SubmitEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (pending) {
      return;
    }
    const found = validateRegistration(form);
    setErrors(found);
    setFailure(null);
    setDuplicate(false);
    if (hasErrors(found)) {
      return;
    }
    setPending(true);
    const email = form.email.trim();
    try {
      await register({ email, password: form.password, fullName: form.fullName.trim() });
    } catch (error) {
      if (isApiError(error) && error.code === 'DUPLICATE_EMAIL') {
        setDuplicate(true);
        setErrors({ email: 'An account with this email already exists.' });
      } else if (isApiError(error) && error.fieldErrors.length > 0) {
        setErrors({
          fullName: error.fieldError('fullName'),
          email: error.fieldError('email'),
          password: error.fieldError('password'),
        });
        setFailure(describeError(error));
      } else {
        setFailure(describeError(error));
      }
      setPending(false);
      return;
    }
    try {
      await signIn(email, form.password);
    } catch {
      const state: LoginRedirectState = { registered: true };
      void navigate('/login', { replace: true, state });
    }
  };

  return (
    <AuthLayout
      title="Create your account"
      subtitle="Students can register with their university email address."
    >
      <div className={styles.notices}>
        {duplicate && (
          <Alert tone="warning" title="Email already registered">
            This email already has an account. <Link to="/login">Sign in instead</Link>.
          </Alert>
        )}
        {failure !== null && (
          <Alert tone="danger" title={failure.title}>
            {failure.message}
          </Alert>
        )}
      </div>
      <form className={styles.form} onSubmit={(event) => void submit(event)} noValidate>
        <TextField
          label="Full name"
          name="fullName"
          autoComplete="name"
          required
          value={form.fullName}
          error={errors.fullName}
          onChange={change('fullName')}
        />
        <TextField
          label="Email"
          type="email"
          name="email"
          autoComplete="email"
          inputMode="email"
          required
          value={form.email}
          error={errors.email}
          onChange={change('email')}
        />
        <TextField
          label="Password"
          type="password"
          name="password"
          autoComplete="new-password"
          required
          hint="8 to 72 characters. A long passphrase is easiest to remember."
          value={form.password}
          error={errors.password}
          onChange={change('password')}
        />
        <TextField
          label="Confirm password"
          type="password"
          name="confirmPassword"
          autoComplete="new-password"
          required
          value={form.confirmPassword}
          error={errors.confirmPassword}
          onChange={change('confirmPassword')}
        />
        <Button type="submit" size="lg" fullWidth loading={pending}>
          Create account
        </Button>
      </form>
      <p className={styles.switch}>
        Already registered? <Link to="/login">Sign in</Link>
      </p>
    </AuthLayout>
  );
}
