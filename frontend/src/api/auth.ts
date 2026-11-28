import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { apiGet, apiPost, HttpError } from './client'

export interface Me {
  username: string
}

const meKey = ['me']

export function useMe() {
  return useQuery({
    queryKey: meKey,
    queryFn: async (): Promise<Me | null> => {
      try {
        return await apiGet<Me>('/api/me')
      } catch (e) {
        if (e instanceof HttpError && e.status === 401) return null
        throw e
      }
    },
    retry: false,
  })
}

export function useLogin() {
  const qc = useQueryClient()
  return useMutation({
    mutationFn: (creds: { username: string; password: string }) =>
      apiPost('/api/auth/login', new URLSearchParams(creds)),
    onSuccess: () => qc.invalidateQueries({ queryKey: meKey }),
  })
}

export function useLogout() {
  const qc = useQueryClient()
  return useMutation({
    mutationFn: () => apiPost('/api/auth/logout'),
    onSuccess: () => qc.setQueryData(meKey, null),
  })
}
