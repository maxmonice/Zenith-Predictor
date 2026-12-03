import { useEffect, useState } from 'react'
import { useLogout, useMe } from './api/auth'
import { CoinPage } from './pages/CoinPage'
import { IntelligencePage } from './pages/IntelligencePage'
import { LoginPage } from './pages/LoginPage'
import { UniversePage } from './pages/UniversePage'

// A few views, so a hash route instead of a router dependency: #/, #/coin/{id}, #/intelligence.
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
      <header className="flex flex-wrap items-center justify-between gap-x-4 gap-y-2 border-b border-zinc-800 px-4 py-3 sm:px-6">
        <nav className="flex flex-wrap items-center gap-x-4 gap-y-1 sm:gap-x-6">
          <a href="#/" className="font-semibold tracking-tight">Zenith Predictor</a>
          {[['#/', 'Universe'], ['#/intelligence', 'Intelligence']].map(([href, label]) => {
            const active = href === '#/intelligence' ? route === href : route !== '#/intelligence'
            return (
              <a key={href} href={href} aria-current={active ? 'page' : undefined}
                className={`text-sm ${active ? 'text-zinc-100' : 'text-zinc-400 hover:text-zinc-200'}`}>{label}</a>
            )
          })}
        </nav>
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
      <main className="mx-auto max-w-7xl p-6">
        {coin ? <CoinPage coinId={Number(coin[1])} /> : route === '#/intelligence' ? <IntelligencePage /> : <UniversePage />}
      </main>
      <footer className="px-6 pb-6 text-xs text-zinc-500">
        Market data powered by CoinPaprika. Candles from Coinbase and Binance. News links and excerpts belong to their publishers. Personal, non-commercial use.
      </footer>
    </div>
  )
}
