/**
 * Loginページのテスト
 */

import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from '@testing-library/react'
import { MemoryRouter, Routes, Route, useLocation } from 'react-router-dom'
import { AuthProvider } from '../../contexts/AuthContext'
import { Login } from '../Login'
import * as api from '../../api'

// APIをモック
vi.mock('../../api', () => ({
  loginApi: vi.fn(),
  getStoredToken: vi.fn(),
  getMember: vi.fn(),
  setStoredToken: vi.fn(),
  removeStoredToken: vi.fn(),
  ApiError: class ApiError extends Error {
    constructor(message: string, public status: number) {
      super(message)
    }
  },
}))

// JWTペイロードのモック作成ヘルパー
const createMockToken = (sub: string, role: string, tenantId: string | null = '00000000-0000-4000-8000-000000000001') => {
  const header = btoa(JSON.stringify({ alg: 'HS256', typ: 'JWT' }))
  const payloadObj: Record<string, unknown> = {
    sub,
    name: 'Test User',
    role,
    exp: Math.floor(Date.now() / 1000) + 3600,
  }
  if (tenantId !== null) {
    payloadObj.tenantId = tenantId
  }
  const payload = btoa(JSON.stringify(payloadObj))
  return `${header}.${payload}.signature`
}

function LocationProbe() {
  const { pathname, search, hash } = useLocation()
  return <div data-testid="login-return-location">{pathname}{search}{hash}</div>
}

const renderLoginPage = (route: string | { pathname: string; state: unknown } = '/login') => {
  return render(
    <MemoryRouter initialEntries={[route]}>
      <AuthProvider>
        <Routes>
          <Route path="/login" element={<Login />} />
          <Route path="/register" element={<div>新規登録ページ</div>} />
          <Route path="/" element={<div>ホームページ</div>} />
          <Route path="/tasks" element={<div>タスクページ</div>} />
          <Route path="/members/:memberId/completed" element={<LocationProbe />} />
        </Routes>
      </AuthProvider>
    </MemoryRouter>
  )
}

describe('Login', () => {
  beforeEach(() => {
    localStorage.clear()
    vi.clearAllMocks()
    vi.mocked(api.getStoredToken).mockReturnValue(null)
  })

  describe('レンダリング', () => {
    it('ログインフォームが表示される', () => {
      renderLoginPage()
      // 見出しを確認（複数あるので getAllByRole を使用）
      const headings = screen.getAllByRole('heading')
      expect(headings.length).toBeGreaterThan(0)
      expect(screen.getByLabelText('メールアドレス')).toBeInTheDocument()
      expect(screen.queryByLabelText('名前')).not.toBeInTheDocument()
    })

    it('新規登録リンクが表示される', () => {
      renderLoginPage()
      expect(screen.getByText('新規登録')).toBeInTheDocument()
    })
  })

  describe('バリデーション', () => {
    it('メールアドレスが空の場合ボタンが無効化される', async () => {
      renderLoginPage()
      fireEvent.change(screen.getByLabelText('パスワード'), { target: { value: 'password' } })

      const button = screen.getByRole('button', { name: 'ログイン' })
      expect(button).toBeDisabled()
    })

    it('メールアドレスの形式が不正な場合ボタンが無効化され送信されない', async () => {
      renderLoginPage()
      fireEvent.change(screen.getByLabelText('メールアドレス'), { target: { value: 'invalid-email' } })
      fireEvent.change(screen.getByLabelText('パスワード'), { target: { value: 'password' } })

      const button = screen.getByRole('button', { name: 'ログイン' })
      expect(button).toBeDisabled()

      fireEvent.click(button)

      expect(api.loginApi).not.toHaveBeenCalled()
    })

    it('パスワードが短すぎる場合ボタンが無効化される', async () => {
      renderLoginPage()
      fireEvent.change(screen.getByLabelText('メールアドレス'), { target: { value: 'user@example.com' } })
      fireEvent.change(screen.getByLabelText('パスワード'), { target: { value: '1234' } }) // 5文字未満

      const button = screen.getByRole('button', { name: 'ログイン' })
      expect(button).toBeDisabled()
    })
  })

  describe('ログイン処理', () => {
    it('認証エラー時にエラーメッセージが表示される', async () => {
      vi.mocked(api.loginApi).mockRejectedValue(new api.ApiError('認証失敗', 401))

      renderLoginPage()
      fireEvent.change(screen.getByLabelText('メールアドレス'), { target: { value: 'notexist@example.com' } })
      fireEvent.change(screen.getByLabelText('パスワード'), { target: { value: 'password' } })

      const button = screen.getByRole('button', { name: 'ログイン' })
      expect(button).not.toBeDisabled()
      fireEvent.click(button)

      await waitFor(() => {
        expect(screen.getByText('メールアドレスまたはパスワードが正しくありません')).toBeInTheDocument()
      })
    })

    it('存在するユーザーでログインするとホームに遷移する', async () => {
      const token = createMockToken('test-user', 'FATHER')
      vi.mocked(api.loginApi).mockResolvedValue({
        token,
        memberId: 'test-user',
        memberName: 'テストユーザー',
        role: 'FATHER'
      })
      vi.mocked(api.getMember).mockResolvedValue({
        id: 'test-user',
        name: 'テストユーザー',
        email: 'test@example.com',
        familyRole: 'FATHER',
        createdAt: new Date().toISOString(),
        updatedAt: new Date().toISOString(),
      })

      renderLoginPage()
      fireEvent.change(screen.getByLabelText('メールアドレス'), { target: { value: 'test@example.com' } })
      fireEvent.change(screen.getByLabelText('パスワード'), { target: { value: 'password' } })

      fireEvent.click(screen.getByRole('button', { name: 'ログイン' }))

      await waitFor(() => {
        expect(screen.getByText('ホームページ')).toBeInTheDocument()
      })
      expect(api.loginApi).toHaveBeenCalledWith({ email: 'test@example.com', password: 'password' })
    })
  })

  it('メールアドレスをtrimし、nameを送らず保護ルートへ戻る', async () => {
    const token = createMockToken('test-user', 'FATHER')
    vi.mocked(api.loginApi).mockResolvedValue({ token, memberId: 'test-user', memberName: 'テストユーザー', role: 'FATHER' })
    vi.mocked(api.getMember).mockResolvedValue({ id: 'test-user', name: 'テストユーザー', email: 'test@example.com', familyRole: 'FATHER', createdAt: '2026-01-01', updatedAt: '2026-01-01' })
    renderLoginPage({ pathname: '/login', state: { from: { pathname: '/tasks' } } })

    fireEvent.change(screen.getByLabelText('メールアドレス'), { target: { value: '  test@example.com  ' } })
    fireEvent.change(screen.getByLabelText('パスワード'), { target: { value: 'password' } })
    fireEvent.click(screen.getByRole('button', { name: 'ログイン' }))

    expect(await screen.findByText('タスクページ')).toBeInTheDocument()
    expect(api.loginApi).toHaveBeenCalledWith({ email: 'test@example.com', password: 'password' })
  })

  it('保護ルートの深いリンク・query・hashをログイン後も保持する', async () => {
    const token = createMockToken('test-user', 'FATHER')
    vi.mocked(api.loginApi).mockResolvedValue({ token, memberId: 'test-user', memberName: 'テストユーザー', role: 'FATHER' })
    vi.mocked(api.getMember).mockResolvedValue({ id: 'test-user', name: 'テストユーザー', email: 'test@example.com', familyRole: 'FATHER', createdAt: '2026-01-01', updatedAt: '2026-01-01' })
    renderLoginPage({
      pathname: '/login',
      state: { from: { pathname: '/members/test-user/completed', search: '?date=2026-12-30', hash: '#history' } },
    })
    fireEvent.change(screen.getByLabelText('メールアドレス'), { target: { value: 'test@example.com' } })
    fireEvent.change(screen.getByLabelText('パスワード'), { target: { value: 'password' } })
    fireEvent.click(screen.getByRole('button', { name: 'ログイン' }))
    expect(await screen.findByTestId('login-return-location')).toHaveTextContent('/members/test-user/completed?date=2026-12-30#history')
  })

  it('許可ルート以外が復帰先のhistory stateに入っていてもホームへ戻る', async () => {
    const token = createMockToken('test-user', 'FATHER')
    vi.mocked(api.loginApi).mockResolvedValue({ token, memberId: 'test-user', memberName: 'テストユーザー', role: 'FATHER' })
    vi.mocked(api.getMember).mockResolvedValue({ id: 'test-user', name: 'テストユーザー', email: 'test@example.com', familyRole: 'FATHER', createdAt: '2026-01-01', updatedAt: '2026-01-01' })
    renderLoginPage({ pathname: '/login', state: { from: { pathname: '/register' } } })
    fireEvent.change(screen.getByLabelText('メールアドレス'), { target: { value: 'test@example.com' } })
    fireEvent.change(screen.getByLabelText('パスワード'), { target: { value: 'password' } })
    fireEvent.click(screen.getByRole('button', { name: 'ログイン' }))
    expect(await screen.findByText('ホームページ')).toBeInTheDocument()
    expect(screen.queryByText('新規登録ページ')).not.toBeInTheDocument()
  })

  it.each(['存在しないアカウント', 'パスワード不一致'])('401で理由(%s)を公開しない', async (reason) => {
    vi.mocked(api.loginApi).mockRejectedValue(new api.ApiError(reason, 401))
    renderLoginPage()
    fireEvent.change(screen.getByLabelText('メールアドレス'), { target: { value: 'test@example.com' } })
    fireEvent.change(screen.getByLabelText('パスワード'), { target: { value: 'password' } })
    fireEvent.click(screen.getByRole('button', { name: 'ログイン' }))
    expect(await screen.findByText('メールアドレスまたはパスワードが正しくありません')).toBeInTheDocument()
    expect(screen.queryByText(reason)).not.toBeInTheDocument()
  })

  describe('ナビゲーション', () => {
    it('新規登録リンクをクリックすると登録ページに遷移する', async () => {
      renderLoginPage()
      fireEvent.click(screen.getByText('新規登録'))
      
      await waitFor(() => {
        expect(screen.getByText('新規登録ページ')).toBeInTheDocument()
      })
    })
  })
})

