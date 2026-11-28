import { useLogout, useMe } from './api/auth'
import { LoginPage } from './pages/LoginPage'

export default function App() {
  const me = useMe()
  const logout = useLogout()

  if (me.isPending) return null
  if (me.isError) {
    return (
      <p role="alert" className="p-8 text-red-400">
        Could not reach the server. Is the backend running on port 8080?
      </p>
    )
  }
  if (!me.data) return <LoginPage />

  return (
    <div className="min-h-screen">
      <header className="flex items-center justify-between border-b border-zinc-800 px-6 py-3">
        <span className="font-semibold tracking-tight">Zenith Predictor</span>
        <div className="flex items-center gap-4 text-sm text-zinc-400">
          <span>{me.data.username}</span>
          <button
            onClick={() => logout.mutate()}
            disabled={logout.isPending}
            className="rounded-md border border-zinc-700 px-3 py-1 text-zinc-200 hover:bg-zinc-800"
          >
            Sign out
          </button>
        </div>
      </header>
      <main className="p-6 text-zinc-400">Market data arrives in milestone M2.2.</main>
    </div>
  )
}
