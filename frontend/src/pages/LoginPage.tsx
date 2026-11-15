import { useState, type SubmitEvent } from 'react';
import { Link, useLocation } from 'react-router';
import { isApiError } from '../api/ApiError';
import { describeError, type ErrorDescription } from '../api/errorMessages';
import { useAuth } from '../auth/authContext';
import type { LoginRedirectState } from '../auth/routeGuards';
import { AuthLayout } from '../components/layout/AuthLayout';
import { Button } from '../components/ui/Button';
import { Alert } from '../components/ui/feedback';
import { TextField } from '../components/ui/form';
import { hasErrors, validateLogin, type FieldErrors } from '../features/auth/validation';
import { useDocumentTitle } from '../hooks/useDocumentTitle';
import styles from './AuthPages.module.css';

/**
 * Sign-in against POST /api/v1/auth/login. On success the session starts and the route guard takes the
 * student on (back to the page that needed sign-in, or the dashboard).
 */
export function LoginPage() {
  useDocumentTitle('Sign in');
  const { signIn, signedOutBecause } = useAuth();
  const state = useLocation().state as LoginRedirectState | null;
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [errors, setErrors] = useState<FieldErrors<'email' | 'password'>>({});
  const [failure, setFailure] = useState<ErrorDescription | null>(null);
  const [pending, setPending] = useState(false);

  const submit = async (event: SubmitEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (pending) {
      return;
    }
    const found = validateLogin(email, password);
    setErrors(found);
    setFailure(null);
    if (hasErrors(found)) {
      return;
    }
    setPending(true);
    try {
      await signIn(email.trim(), password);
    } catch (error) {
      if (isApiError(error) && error.fieldErrors.length > 0) {
        setErrors({ email: error.fieldError('email'), password: error.fieldError('password') });
      }
      setFailure(describeError(error));
      setPending(false);
    }
  };

  return (
    <AuthLayout title="Sign in" subtitle="Use your university library account to reserve a study seat.">
      <div className={styles.notices}>
        {state?.registered === true && (
          <Alert tone="success" title="Account created">
            Sign in with your new account to continue.
          </Alert>
        )}
        {signedOutBecause === 'expired' && (
          <Alert tone="warning" title="Your session has ended">
            Sign in again to continue where you left off.
          </Alert>
        )}
        {signedOutBecause === 'signed-out' && <Alert tone="info">You’ve signed out.</Alert>}
        {failure !== null && (
          <Alert tone="danger" title={failure.title}>
            {failure.message}
          </Alert>
        )}
      </div>
      <form className={styles.form} onSubmit={(event) => void submit(event)} noValidate>
        <TextField
          label="Email"
          type="email"
          name="email"
          autoComplete="username"
          inputMode="email"
          required
          value={email}
          error={errors.email}
          onChange={(event) => {
            setEmail(event.target.value);
          }}
        />
        <TextField
          label="Password"
          type="password"
          name="password"
          autoComplete="current-password"
          required
          value={password}
          error={errors.password}
          onChange={(event) => {
            setPassword(event.target.value);
          }}
        />
        <Button type="submit" size="lg" fullWidth loading={pending}>
          Sign in
        </Button>
      </form>
      <p className={styles.switch}>
        New here? <Link to="/register">Create a student account</Link>
      </p>
      <p className={styles.footnote}>
        For your security you stay signed in only while this tab is open: reloading the page signs you out.
      </p>
    </AuthLayout>
  );
}
