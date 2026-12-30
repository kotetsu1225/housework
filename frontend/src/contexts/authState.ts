import { createContext, useContext } from 'react'
import type { User, FamilyRole } from '../types'

/**
 * 認証コンテキストの型定義
 */
interface AuthContextType {
  /** 現在のユーザー */
  user: User | null
  /** 認証状態 */
  isAuthenticated: boolean
  /** 初期化中（セッション復元中） */
  isInitializing: boolean
  /** ローディング状態（認証操作中） */
  loading: boolean
  /** エラーメッセージ */
  error: string | null
  /**
   * ログイン（バックエンドの/api/auth/loginを使用）
   * @param email - メールアドレス
   * @param password - パスワード
   * @returns ログイン成功したかどうか
   */
  login: (email: string, password: string) => Promise<boolean>
  /** ログアウト */
  logout: () => void
  /**
   * 新規登録（バックエンドの/api/auth/registerを使用）
   * @param familyName - 家族の名前
   * @param name - メンバー名
   * @param email - メールアドレス
   * @param role - 家族の役割
   * @param password - パスワード
   * @returns 登録成功したかどうか
   */
  register: (
    familyName: string,
    name: string,
    email: string,
    role: FamilyRole,
    password: string
  ) => Promise<boolean>
  /** エラーをクリア */
  clearError: () => void
}

export const AuthContext = createContext<AuthContextType | undefined>(undefined)

/**
 * 認証フック
 *
 * AuthProviderの子コンポーネントでのみ使用可能です。
 *
 * @throws AuthProvider外で使用された場合
 *
 * @example
 * ```tsx
 * function MyComponent() {
 *   const { user, login, logout, register } = useAuth()
 *
 *   const handleLogin = async () => {
 *     const success = await login('taro@example.com', 'password123')
 *     if (success) {
 *       console.log('ログイン成功')
 *     }
 *   }
 * }
 * ```
 */
export function useAuth() {
  const context = useContext(AuthContext)
  if (!context) {
    throw new Error('useAuth must be used within an AuthProvider')
  }
  return context
}
