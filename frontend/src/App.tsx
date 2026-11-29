import { useEffect, useState } from 'react'
import { useLogout, useMe } from './api/auth'
import { CoinPage } from './pages/CoinPage'
import { LoginPage } from './pages/LoginPage'
import { UniversePage } from './pages/UniversePage'

// Two views, so a hash route instead of a router dependency: #/ and #/coin/{id}.
function useHashRoute(): string {
  const [hash, setHash] = useState(window.location.hash)
  useEffect(() => {
    const on = () => setHash(window.location.hash)
    window.addEventListener('hashchange', on)
    return () => window.removeEventListener('hashchange', on)
  }, [])
  return hash
}

export default function App() {
  const me = useMe()
  const logout = useLogout()
  const route = useHashRoute()

  if (me.isPending) return null
  if (me.isError) {
    return (
      <p role="alert" className="p-8 text-red-400">
        Could not reach the server. Is the backend running on port 8080?
      </p>
    )
  }
  if (!me.data) return <LoginPage />

  const coin = /^#\/coin\/(\d+)$/.exec(route)
  return (
    <div className="min-h-screen">
      <header className="flex items-center justify-between border-b border-zinc-800 px-6 py-3">
        <a href="#/" className="font-semibold tracking-tight">Zenith Predictor</a>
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
      <main className="mx-auto max-w-7xl p-6">{coin ? <CoinPage coinId={Number(coin[1])} /> : <UniversePage />}</main>
      <footer className="px-6 pb-6 text-xs text-zinc-500">
        Market data powered by CoinPaprika. Candles from Coinbase and Binance. Personal, non-commercial use.
      </footer>
    </div>
  )
}
