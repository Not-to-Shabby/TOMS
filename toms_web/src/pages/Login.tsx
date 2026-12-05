import { useRef, useState, type FormEvent } from 'react';
import { isAxiosError } from 'axios';
import { useAuth } from '../lib/auth';

export function loginErrorMessage(err: unknown): string {
  if (isAxiosError(err)) {
    if (err.response?.status === 401) return 'Wrong username or password.';
    if (err.response?.status === 429) {
      const wait = Number(err.response.headers['retry-after']);
      return wait > 0
        ? `Too many failed attempts. Try again in ${Math.ceil(wait / 60)} minute(s).`
        : 'Too many failed attempts. Try again later.';
    }
    if (!err.response) return 'Cannot reach the server. Check your connection.';
  }
  return 'Sign-in failed. Please try again.';
}

export default function Login() {
  const { signIn } = useAuth();
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const passwordRef = useRef<HTMLInputElement>(null);

  async function submit(e: FormEvent) {
    e.preventDefault();
    if (busy) return;
    setBusy(true);
    setError(null);
    try {
      await signIn(username.trim(), password);
    } catch (err) {
      setError(loginErrorMessage(err));
      setPassword('');
      // The cleared password disables the button that had focus; put the cursor where the next try starts.
      passwordRef.current?.focus();
    } finally {
      setBusy(false);
    }
  }

  return (
    <main className="login-page">
      <form onSubmit={submit} className="login-form" aria-labelledby="login-title">
        <div>
          <h1 id="login-title" className="login-wordmark">TOMS</h1>
          <p className="login-sub">Sign in to the fleet dashboard</p>
        </div>
        <label className="field">
          <span>Username</span>
          <input value={username} onChange={(e) => setUsername(e.target.value)} autoComplete="username" autoFocus required />
        </label>
        <label className="field">
          <span>Password</span>
          <input ref={passwordRef} type="password" value={password} onChange={(e) => setPassword(e.target.value)} autoComplete="current-password" required />
        </label>
        {error && (
          <p role="alert" className="login-error">
            {error}
          </p>
        )}
        <button type="submit" className="btn-primary" disabled={busy || !username || !password}>
          {busy ? 'Signing in…' : 'Sign in'}
        </button>
      </form>
    </main>
  );
}
