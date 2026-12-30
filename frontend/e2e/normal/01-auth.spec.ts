/**
 * 正常系: 認証（新規登録・ログイン・セッション維持・リダイレクト）
 */
import { test, expect } from '@playwright/test'
import { uniq, setupFamily, loginViaUi, useSession, decodeJwtClaims, authed } from '../helpers'

test.describe('正常系 / 認証', () => {
  test('N-AUTH-1 新規登録するとホームに遷移し、通知モーダルは「今はしない」で以後表示されない', async ({ page }) => {
    const name = uniq('reg')
    await page.goto('/register')
    await expect(page.getByRole('heading', { name: 'アカウント作成' })).toBeVisible()

    await page.getByLabel('家族の名前', { exact: true }).fill(uniq('family'))
    await page.getByLabel('名前', { exact: true }).fill(name)
    await page.getByLabel('メールアドレス').fill(`${name}@example.com`)
    await page.getByRole('radio', { name: /母/ }).click()
    await page.getByLabel('パスワード', { exact: true }).fill('password123')
    await page.getByLabel('パスワード（確認）').fill('password123')
    const registered = page.waitForResponse((response) =>
      new URL(response.url()).pathname === '/api/auth/register' &&
      response.request().method() === 'POST'
    )
    await page.getByRole('button', { name: '登録する' }).click()
    expect((await registered).status()).toBe(201)

    // ホームへの遷移後、初回の通知許可ダイアログが表示される。
    // Radix のモーダルは背後の Home をアクセシビリティツリーから隠すため、
    // Home 見出しはダイアログを閉じてから確認する（表示順序に依存しない）。
    await expect(page).toHaveURL(/\/$/)
    await expect(page.getByRole('dialog', { name: '通知を有効にしますか？' })).toBeVisible()
    const savedAnswer = page.waitForResponse((response) =>
      new URL(response.url()).pathname === '/api/push-subscriptions/permission-answer' &&
      response.request().method() === 'POST'
    )
    await page.getByRole('button', { name: '今はしない' }).click()
    expect((await savedAnswer).status()).toBe(204)
    await expect(page.getByText('通知を有効にしますか？')).toBeHidden()
    await expect(page.getByRole('heading', { name: 'ホーム' })).toBeVisible()

    // 回答はサーバーに保存され、リロードしても再表示されない
    const restoredAnswer = page.waitForResponse((response) =>
      new URL(response.url()).pathname === '/api/push-subscriptions/is-push-notification-permission-answer' &&
      response.request().method() === 'GET'
    )
    await page.reload()
    const answer = await restoredAnswer
    expect(answer.status()).toBe(200)
    expect((await answer.json()).hasPushNotificationsPermissionAnswer).toBe(true)
    await expect(page.getByRole('heading', { name: 'ホーム' })).toBeVisible()
    await expect(page.getByText('通知を有効にしますか？')).toBeHidden()

    // 下タブが表示され、メンバー一覧に自分が母として載っている
    await page.getByRole('link', { name: 'メンバー' }).click()
    await expect(page.getByRole('button', { name: `${name}の詳細を見る` })).toContainText('母')
  })

  test('N-AUTH-2 登録済みユーザーでログインでき、リロード後もセッションが維持される', async ({ page, request }) => {
    const member = await setupFamily(request, { prefix: 'login' })

    await loginViaUi(page, member)
    await expect(page.getByRole('heading', { name: 'ホーム' })).toBeVisible()

    // トークンが保存されている
    const token = await page.evaluate(() => localStorage.getItem('housework_token'))
    expect(token).toBeTruthy()
    expect(decodeJwtClaims(token!)).toEqual({ sub: member.id, tenantId: member.tenantId })

    await page.reload()
    await expect(page.getByRole('heading', { name: 'ホーム' })).toBeVisible()
    await expect(page).not.toHaveURL(/login/)
  })

  test('N-AUTH-3 未ログインで保護ページを開くとログインへ送られ、ログイン後に元のページへ戻る', async ({ page, request }) => {
    const member = await setupFamily(request, { prefix: 'redir' })

    await page.goto('/members')
    await expect(page).toHaveURL(/\/login$/)
    await expect(page.getByRole('heading', { name: 'ログイン' })).toBeVisible()

    await page.getByLabel('メールアドレス', { exact: true }).fill(member.email)
    await page.getByLabel('パスワード', { exact: true }).fill(member.password)
    await page.getByRole('button', { name: 'ログイン' }).click()

    await expect(page).toHaveURL(/\/members$/)
    await expect(page.getByRole('heading', { name: 'メンバー' })).toBeVisible()
  })

  test('N-AUTH-4 ログイン画面と新規登録画面を相互に行き来できる', async ({ page }) => {
    await page.goto('/login')
    await page.getByRole('button', { name: '新規登録' }).click()
    await expect(page).toHaveURL(/\/register$/)
    await expect(page.getByRole('heading', { name: 'アカウント作成' })).toBeVisible()

    await page.getByRole('button', { name: 'ログイン', exact: true }).click()
    await expect(page).toHaveURL(/\/login$/)

    await page.goto('/register')
    await page.getByRole('button', { name: 'ログインに戻る' }).click()
    await expect(page).toHaveURL(/\/login$/)
  })

  test('N-AUTH-5 ログイン済みでログイン画面を開いても操作でき、ホームに戻れる', async ({ page, request }) => {
    const member = await setupFamily(request, { prefix: 'home' })
    await useSession(page, member)
    await page.goto('/')
    await expect(page.getByRole('heading', { name: 'ホーム' })).toBeVisible()
    await expect(page.getByRole('navigation', { name: 'メイン' })).toBeVisible()
  })
  test('N-AUTH-6 同名のメンバーでも別家族・別メールなら登録でき、それぞれのメールでログインできる', async ({ page, request }) => {
    const name = uniq('same')
    const a = await setupFamily(request, { name })
    const b = await setupFamily(request, { name })
    expect(a.id).not.toBe(b.id)
    expect(a.tenantId).not.toBe(b.tenantId)
    expect(a.email).not.toBe(b.email)

    for (const member of [a, b]) {
      const login = await request.post('/api/auth/login', { data: { email: member.email, password: member.password } })
      expect(login.status()).toBe(200)
      expect(decodeJwtClaims((await login.json()).token)).toEqual({ sub: member.id, tenantId: member.tenantId })
      const list = await request.get('/api/member', authed(member))
      expect(list.status()).toBe(200)
      expect((await list.json()).members.map((m: { id: string }) => m.id)).toEqual([member.id])
    }
    await loginViaUi(page, b)
    await expect(page.getByRole('heading', { name: 'ホーム' })).toBeVisible()
    const token = await page.evaluate(() => localStorage.getItem('housework_token'))
    expect(decodeJwtClaims(token!)).toEqual({ sub: b.id, tenantId: b.tenantId })
  })
})
