export class HttpError extends Error {
  readonly status: number
  constructor(status: number) {
    super(`HTTP ${status}`)
    this.status = status
  }
}

function readCookie(name: string): string | null {
  const hit = document.cookie.split('; ').find((c) => c.startsWith(`${name}=`))
  const value = hit?.slice(name.length + 1)
  return value ? decodeURIComponent(value) : null
}

// Login and logout rotate the token (the cookie disappears), so fetch a fresh one whenever it's missing.
async function csrfToken(): Promise<string> {
  let token = readCookie('XSRF-TOKEN')
  if (!token) {
    await fetch('/api/auth/csrf')
    token = readCookie('XSRF-TOKEN')
  }
  if (!token) throw new Error('Could not obtain a CSRF token')
  return token
}

export async function apiGet<T>(path: string): Promise<T> {
  const res = await fetch(path)
  if (!res.ok) throw new HttpError(res.status)
  return res.json() as Promise<T>
}

export async function apiPost(path: string, body?: URLSearchParams): Promise<void> {
  const res = await fetch(path, {
    method: 'POST',
    headers: { 'X-XSRF-TOKEN': await csrfToken() },
    body,
  })
  if (!res.ok) throw new HttpError(res.status)
}
