import { useState, type FormEvent } from 'react'
import { useLogin } from '../api/auth'
import { HttpError } from '../api/client'

export function LoginPage() {
  const login = useLogin()
  const [username, setUsername] = useState('')
  const [password, setPassword] = useState('')

  function submit(e: FormEvent) {
    e.preventDefault()
    login.mutate({ username, password })
  }

  const error = login.error
    ? login.error instanceof HttpError && login.error.status === 401
      ? 'Invalid username or password.'
      : 'Could not reach the server. Is the backend running?'
    : null

  return (
    <main className="grid min-h-screen place-items-center px-4">
      <form onSubmit={submit} className="w-full max-w-sm space-y-5 rounded-lg border border-zinc-800 bg-zinc-900 p-8">
        <div>
          <h1 className="text-lg font-semibold tracking-tight">Zenith Predictor</h1>
          <p className="text-sm text-zinc-400">Crypto research terminal</p>
        </div>

        <label className="block space-y-1.5">
          <span className="text-sm text-zinc-300">Username</span>
          <input
            className="w-full rounded-md border border-zinc-700 bg-zinc-950 px-3 py-2 outline-none focus:border-emerald-500"
            autoComplete="username"
            required
            value={username}
            onChange={(e) => setUsername(e.target.value)}
          />
        </label>

        <label className="block space-y-1.5">
          <span className="text-sm text-zinc-300">Password</span>
          <input
            type="password"
            className="w-full rounded-md border border-zinc-700 bg-zinc-950 px-3 py-2 outline-none focus:border-emerald-500"
            autoComplete="current-password"
            required
            value={password}
            onChange={(e) => setPassword(e.target.value)}
          />
        </label>

        {error && (
          <p role="alert" className="text-sm text-red-400">
            {error}
          </p>
        )}

        <button
          type="submit"
          disabled={login.isPending}
          className="w-full rounded-md bg-emerald-600 px-3 py-2 font-medium text-white hover:bg-emerald-500 disabled:opacity-60"
        >
          {login.isPending ? 'Signing in…' : 'Sign in'}
        </button>
      </form>
    </main>
  )
}
