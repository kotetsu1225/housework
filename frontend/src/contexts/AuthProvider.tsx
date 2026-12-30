/**
 * 認証コンテキスト
 *
 * JWT認証によるメンバー認証の状態管理とバックエンドAPI連携を提供
 * @see backend/src/main/kotlin/com/task/presentation/Auth.kt
 */

import {
  useState,
  useEffect,
  useCallback,
  ReactNode,
} from 'react'
import {
  loginApi,
  registerApi,
  ApiError,
  getStoredToken,
  setStoredToken,
  removeStoredToken,
  getMember,
} from '../api'
import type { User, FamilyRole } from '../types'
import { AuthContext } from './authState'

/** ローカルストレージのキー */
const STORAGE_KEYS = {
  CURRENT_USER: 'housework_currentUser',
} as const

/**
 * JWTトークンからペイロードをデコードする
 * @param token - JWTトークン
 * @returns デコードされたペイロード
 */
function decodeJwtPayload(token: string): {
  sub: string // memberId
  name: string
  role: string
  /** テナント（家族）ID。旧トークンには存在しない場合がある */
  tenantId?: string
  exp: number
} | null {
  try {
    const base64Url = token.split('.')[1]
    const base64 = base64Url.replace(/-/g, '+').replace(/_/g, '/')
    const jsonPayload = decodeURIComponent(
      atob(base64)
        .split('')
        .map((c) => '%' + ('00' + c.charCodeAt(0).toString(16)).slice(-2))
        .join('')
    )
    return JSON.parse(jsonPayload)
  } catch {
    return null
  }
}

/**
 * トークンが有効期限内かつ有効なtenantIdを持つかチェックする
 * @param token - JWTトークン
 * @returns 有効ならtrue
 */
function validTokenPayload(token: string) {
  const payload = decodeJwtPayload(token)
  // UI のセッション判定。署名・認可の確認は必ずバックエンドが行う。
  if (
    !payload ||
    typeof payload.tenantId !== 'string' ||
    !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(payload.tenantId) ||
    !Number.isFinite(payload.exp) ||
    payload.exp * 1000 <= Date.now()
  ) return null
  return { ...payload, tenantId: payload.tenantId }
}

/**
 * 認証プロバイダー
 *
 * アプリケーション全体で認証状態を管理します。
 * バックエンドのAuth APIと連携し、JWT認証によるログイン・登録機能を提供します。
 *
 * @example
 * ```tsx
 * function App() {
 *   return (
 *     <AuthProvider>
 *       <AppContent />
 *     </AuthProvider>
 *   )
 * }
 * ```
 */
export function AuthProvider({ children }: { children: ReactNode }) {
  const [user, setUser] = useState<User | null>(null)
  const [isInitializing, setIsInitializing] = useState(true)
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState<string | null>(null)

  /**
   * セッションをクリア（トークンとユーザー情報を削除）
   */
  const clearSession = useCallback(() => {
    removeStoredToken()
    localStorage.removeItem(STORAGE_KEYS.CURRENT_USER)
    setUser(null)
  }, [])

  /**
   * ユーザー情報をローカルストレージに保存
   */
  const saveUserToStorage = useCallback((userData: User) => {
    localStorage.setItem(STORAGE_KEYS.CURRENT_USER, JSON.stringify(userData))
  }, [])

  /**
   * トークンからユーザー情報を復元
   */
  const restoreUserFromToken = useCallback(async (token: string): Promise<User | null> => {
    const payload = validTokenPayload(token)
    if (!payload) return null

    // ローカルストレージからユーザー情報を取得
    const storedUser = localStorage.getItem(STORAGE_KEYS.CURRENT_USER)
    if (storedUser) {
      try {
        const parsed = JSON.parse(storedUser) as User
        // 保存済みユーザーはトークンと同じメンバーのときだけ使い、tenantId は常にトークンの値にする
        // (マルチテナント化より前に保存されたデータには tenantId が無いため)
        if (parsed.id === payload.sub && (parsed.tenantId === undefined || parsed.tenantId === payload.tenantId)) {
          return { ...parsed, tenantId: payload.tenantId }
        }
      } catch {
        // パース失敗時はAPIから取得
      }
    }

    // APIからメンバー情報を取得
    try {
      const member = await getMember(payload.sub)
      return {
        id: member.id,
        name: member.name,
        email: member.email,
        role: member.familyRole,
        tenantId: payload.tenantId,
        createdAt: new Date().toISOString(),
      }
    } catch {
      return null
    }
  }, [])

  /**
   * 初期化: 保存されたトークンから認証状態を復元
   */
  useEffect(() => {
    const initAuth = async () => {
      const token = getStoredToken()

      if (token && validTokenPayload(token)) {
        const userData = await restoreUserFromToken(token)
        if (userData) {
          setUser(userData)
        } else {
          // ユーザー情報の取得に失敗した場合はセッションクリア
          clearSession()
        }
      } else if (token) {
        // トークンが期限切れの場合はクリア
        clearSession()
      }

      setIsInitializing(false)
    }

    initAuth()
  }, [restoreUserFromToken, clearSession])

  /**
   * ログイン処理
   *
   * バックエンドの/api/auth/loginエンドポイントを呼び出し、
   * JWTトークンを取得してセッションを開始します。
   */
  const login = useCallback(
    async (email: string, password: string): Promise<boolean> => {
      setLoading(true)
      setError(null)

      try {
        // バックエンドにログインリクエスト
        const response = await loginApi({ email, password })

        // 旧 tenant なし・不正な期限/tenant のトークンは保存せずセッションを破棄する。
        const payload = validTokenPayload(response.token)
        if (!payload) {
          clearSession()
          setError('トークンの解析に失敗しました')
          return false
        }
        setStoredToken(response.token)

        // ログイン時はAPIからメンバー情報を取得してemailを取得
        const member = await getMember(payload.sub).catch((err: unknown) => {
          clearSession()
          throw err
        })
        const userData: User = {
          id: payload.sub,
          name: response.memberName,
          email: member.email,
          role: payload.role as FamilyRole,
          tenantId: payload.tenantId,
          createdAt: new Date().toISOString(),
        }

        setUser(userData)
        saveUserToStorage(userData)
        return true
      } catch (err) {
        if (err instanceof ApiError) {
          if (err.status === 401) {
            setError('メールアドレスまたはパスワードが正しくありません')
          } else {
            setError(err.message)
          }
        } else if (err instanceof Error) {
          setError(err.message)
        } else {
          setError('ログインに失敗しました')
        }
        return false
      } finally {
        setLoading(false)
      }
    },
    [saveUserToStorage, clearSession]
  )

  /**
   * 新規登録処理
   *
   * バックエンドの/api/auth/registerエンドポイントを呼び出し、
   * メンバーを作成してJWTトークンを取得します。
   */
  const register = useCallback(
    async (
      familyName: string,
      name: string,
      email: string,
      role: FamilyRole,
      password: string
    ): Promise<boolean> => {
      setLoading(true)
      setError(null)

      try {
        // バックエンドに登録リクエスト
        const response = await registerApi({
          familyName,
          name,
          email,
          familyRole: role,
          password,
        })

        // 旧 tenant なし・不正な期限/tenant のトークンは保存せずセッションを破棄する。
        const payload = validTokenPayload(response.token)
        if (!payload) {
          clearSession()
          setError('トークンの解析に失敗しました')
          return false
        }
        setStoredToken(response.token)

        const userData: User = {
          id: payload.sub,
          name: response.memberName,
          email: email,
          role: payload.role as FamilyRole,
          tenantId: payload.tenantId,
          createdAt: new Date().toISOString(),
        }

        setUser(userData)
        saveUserToStorage(userData)
        return true
      } catch (err) {
        if (err instanceof ApiError) {
          if (err.status === 409) {
            // email重複エラーをユーザーにわかりやすく表示
            setError('このメールアドレスは既に登録されています')
          } else {
            setError(err.message)
          }
        } else if (err instanceof Error) {
          setError(err.message)
        } else {
          setError('登録に失敗しました')
        }
        return false
      } finally {
        setLoading(false)
      }
    },
    [saveUserToStorage, clearSession]
  )

  /**
   * ログアウト処理
   */
  const logout = useCallback(() => {
    setError(null)
    clearSession()
  }, [clearSession])

  /**
   * エラーをクリア
   */
  const clearError = useCallback(() => {
    setError(null)
  }, [])

  return (
    <AuthContext.Provider
      value={{
        user,
        isAuthenticated: !!user,
        isInitializing,
        loading,
        error,
        login,
        logout,
        register,
        clearError,
      }}
    >
      {children}
    </AuthContext.Provider>
  )
}
