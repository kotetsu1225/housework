/**
 * ログイン後の復帰先は App.tsx の保護ルートだけを許可する。
 * history.state は信頼せず、任意のURLや相対パスを navigate に渡さない。
 * 実際のリソース認可はバックエンド側で行う。
 */
interface LoginReturnPath {
  pathname: string
  search: string
  hash: string
}

const STATIC_PATHS = new Set(['/', '/tasks', '/tasks/list', '/executions/completed', '/members'])
const MEMBER_PATH = /^\/members\/[a-zA-Z0-9_-]{1,80}(?:\/completed)?$/i
const MAX_PATH_LENGTH = 512
const MAX_SUFFIX_LENGTH = 2048

function hasWhitespaceOrControl(value: string): boolean {
  return Array.from(value).some((character) => {
    const code = character.charCodeAt(0)
    return code <= 32 || code === 127
  })
}

function safeSuffix(value: unknown, prefix: '?' | '#'): string {
  if (
    typeof value !== 'string' ||
    !value.startsWith(prefix) ||
    value.length > MAX_SUFFIX_LENGTH ||
    hasWhitespaceOrControl(value) ||
    (prefix === '?' && value.includes('#'))
  ) return ''
  return value
}

function isProtectedPath(pathname: unknown): pathname is string {
  if (
    typeof pathname !== 'string' ||
    pathname.length > MAX_PATH_LENGTH ||
    pathname.startsWith('//') ||
    hasWhitespaceOrControl(pathname)
  ) return false
  // 末尾スラッシュは通常のReact Routerルーティングで許容されるため保持する。
  const normalized = pathname.length > 1 && pathname.endsWith('/') ? pathname.slice(0, -1) : pathname
  // 空/相対/外部URL、余分なスラッシュ、dot segment、エンコードされた区切り等は
  // 列挙したルートまたは限定されたメンバーIDの形式に合致しない。
  return STATIC_PATHS.has(normalized.toLowerCase()) || MEMBER_PATH.test(normalized)
}

export function getLoginReturnPath(state: unknown): LoginReturnPath {
  const fallback = { pathname: '/', search: '', hash: '' }
  if (!state || typeof state !== 'object') return fallback
  const from = (state as { from?: unknown }).from
  if (!from || typeof from !== 'object') return fallback

  const { pathname, search, hash } = from as Record<string, unknown>
  if (!isProtectedPath(pathname)) return fallback

  // pathname/search/hash を別フィールドで返し、URLの再解釈を避ける。
  return {
    pathname,
    search: safeSuffix(search, '?'),
    hash: safeSuffix(hash, '#'),
  }
}
