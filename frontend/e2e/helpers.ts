/**
 * E2E 共通ヘルパー
 *
 * - 一意な名前の生成（DB を共有するので、テストごとに別ユーザー・別タスク名を使う）
 * - API 経由のセットアップ（登録、タスク定義作成、通知回答）
 * - ブラウザへのセッション注入（アプリと同じ localStorage キーを使う）
 */
import { expect, type APIRequestContext, type Page } from '@playwright/test'

export type FamilyRole = 'FATHER' | 'MOTHER' | 'BROTHER' | 'SISTER'

export interface TestMember {
  id: string
  tenantId: string
  name: string
  email: string
  role: FamilyRole
  password: string
  token: string
}

/** 短い一意サフィックス（名前は同一家族内、email は全体で一意） */
export function uniq(prefix: string): string {
  return `${prefix}${Date.now().toString(36).slice(-5)}${Math.random().toString(36).slice(2, 5)}`
}

/** Asia/Tokyo の今日（バックエンドの AppTimeZone と揃える） */
export function todayJst(offsetDays = 0): string {
  const d = new Date(Date.now() + offsetDays * 86_400_000)
  return d.toLocaleDateString('sv-SE', { timeZone: 'Asia/Tokyo' })
}

/** 'HH:mm' を、JST の指定日のその時刻を表す ISO 文字列にする */
export function jstTimeToIso(date: string, time: string): string {
  return new Date(`${date}T${time}:00+09:00`).toISOString()
}

/** 'yyyy-MM-dd' → 'M月d日'（カレンダーの aria-label と同じ書式） */
export function toMonthDayLabel(date: string): string {
  const [, m, d] = date.split('-').map(Number)
  return `${m}月${d}日`
}

export function decodeJwtClaims(token: string): { sub: string; tenantId: string } {
  const payload = JSON.parse(Buffer.from(token.split('.')[1], 'base64url').toString('utf8'))
  expect(payload.sub).toMatch(/^[0-9a-f-]{36}$/i)
  expect(payload.tenantId).toMatch(/^[0-9a-f-]{36}$/i)
  return { sub: payload.sub, tenantId: payload.tenantId }
}

interface MemberOptions {
  prefix?: string
  name?: string
  email?: string
  role?: FamilyRole
  password?: string
}

interface FamilyOptions extends MemberOptions {
  familyName?: string
}

function memberData(opts: MemberOptions) {
  return {
    name: opts.name ?? uniq(opts.prefix ?? 'u'),
    email: opts.email ?? `${uniq('e2e')}@example.com`,
    password: opts.password ?? 'password123',
    familyRole: opts.role ?? 'FATHER' as FamilyRole,
  }
}

/** 新規登録 API で独立した家族（tenant）と最初のメンバーを作る。 */
export async function registerFamily(
  request: APIRequestContext,
  opts: FamilyOptions = {}
): Promise<TestMember> {
  const data = memberData(opts)
  const res = await request.post('/api/auth/register', {
    data: { ...data, familyName: opts.familyName ?? uniq('family') },
  })
  expect(res.status(), await res.text()).toBe(201)
  const body = await res.json()
  const { sub, tenantId } = decodeJwtClaims(body.token)
  return { id: sub, tenantId, name: data.name, email: data.email, role: data.familyRole, password: data.password, token: body.token }
}

/** 同一家族のメンバー追加は認証付き create API → メールログイン（登録APIではない）。 */
export async function createFamilyMember(
  request: APIRequestContext,
  familyMember: TestMember,
  opts: MemberOptions = {}
): Promise<TestMember> {
  const data = memberData(opts)
  const created = await request.post('/api/member/create', { ...authed(familyMember), data })
  expect(created.status(), await created.text()).toBe(201)
  const createdBody = await created.json()
  const login = await request.post('/api/auth/login', { data: { email: data.email, password: data.password } })
  expect(login.status(), await login.text()).toBe(200)
  const { token } = await login.json()
  const { sub, tenantId } = decodeJwtClaims(token)
  expect(sub).toBe(createdBody.id)
  expect(tenantId).toBe(familyMember.tenantId)
  return { id: sub, tenantId, name: data.name, email: data.email, role: data.familyRole, password: data.password, token }
}

/** 通知許可モーダルに「今はしない」と答えた状態にする（ホームでモーダルが出なくなる） */
export async function answerNotificationPrompt(request: APIRequestContext, member: TestMember): Promise<void> {
  const res = await request.post('/api/push-subscriptions/permission-answer', {
    headers: { Authorization: `Bearer ${member.token}` },
    data: { value: false },
  })
  expect(res.status(), await res.text()).toBe(204)
}

/** 別々の家族（tenant）を登録 + 通知回答済み。 */
export async function setupFamily(
  request: APIRequestContext,
  opts: FamilyOptions = {}
): Promise<TestMember> {
  const member = await registerFamily(request, opts)
  await answerNotificationPrompt(request, member)
  return member
}

/** 既存の家族にメンバーを追加 + 通知回答済み。 */
export async function setupFamilyMember(
  request: APIRequestContext,
  familyMember: TestMember,
  opts: MemberOptions = {}
): Promise<TestMember> {
  const member = await createFamilyMember(request, familyMember, opts)
  await answerNotificationPrompt(request, member)
  return member
}

/** セッションは最初の同一オリジンのページだけに注入。
 * reload / redirect では再注入しないため、期限切れ・401による削除も検証できる。
 */
export async function useSession(page: Page, member: TestMember): Promise<void> {
  await page.addInitScript(
    ({ token, user }) => {
      if (!['http:', 'https:'].includes(location.protocol)) return
      if (sessionStorage.getItem('housework_e2e_session_seeded')) return
      sessionStorage.setItem('housework_e2e_session_seeded', 'true')
      localStorage.setItem('housework_token', token)
      localStorage.setItem('housework_currentUser', JSON.stringify(user))
    },
    {
      token: member.token,
      user: { id: member.id, tenantId: member.tenantId, name: member.name, email: member.email, role: member.role, createdAt: new Date().toISOString() },
    }
  )
}

export interface CreateTaskOptions {
  name: string
  description?: string
  scope?: 'FAMILY' | 'PERSONAL'
  ownerMemberId?: string | null
  point?: number
  /** 'HH:mm' */
  startTime?: string
  endTime?: string
  /** 省略時は今日から毎日 */
  schedule?:
    | { type: 'OneTime'; deadline: string }
    | { type: 'Recurring'; pattern: { type: 'Daily'; skipWeekends: boolean } | { type: 'Weekly'; dayOfWeek: string } | { type: 'Monthly'; dayOfMonth: number }; startDate: string; endDate: string | null }
}

export function buildTaskRequest(opts: CreateTaskOptions) {
  const today = todayJst()
  return {
    name: opts.name,
    description: opts.description ?? '',
    scheduledTimeRange: {
      startTime: jstTimeToIso(today, opts.startTime ?? '09:00'),
      endTime: jstTimeToIso(today, opts.endTime ?? '10:00'),
    },
    scope: opts.scope ?? 'FAMILY',
    ownerMemberId: opts.ownerMemberId ?? null,
    schedule: opts.schedule ?? { type: 'Recurring', pattern: { type: 'Daily', skipWeekends: false }, startDate: today, endDate: null },
    point: opts.point ?? 10,
  }
}

/** タスク定義を API で作る。今日が対象日なら当日分の実行も同時に作られる（同期イベント） */
export async function createTask(request: APIRequestContext, member: TestMember, opts: CreateTaskOptions) {
  const res = await request.post('/api/task-definitions/create', {
    headers: { Authorization: `Bearer ${member.token}` },
    data: buildTaskRequest(opts),
  })
  expect(res.status(), await res.text()).toBe(201)
  return (await res.json()) as { id: string; name: string }
}

/** 今日のダッシュボードから、タスク名で実行IDを引く */
export async function findTodayExecution(request: APIRequestContext, member: TestMember, taskName: string) {
  const res = await request.get(`/api/dashboard?date=${todayJst()}`, {
    headers: { Authorization: `Bearer ${member.token}` },
  })
  expect(res.ok()).toBeTruthy()
  const body = await res.json()
  const task = (body.todayTasks as Array<{ taskName: string; taskExecutionId: string; status: string }>).find((t) => t.taskName === taskName)
  expect(task, `today's execution for ${taskName}`).toBeTruthy()
  return task!
}

/** 認証付きの API 呼び出し（異常系の API レベル検証用） */
export function authed(member: TestMember) {
  return { headers: { Authorization: `Bearer ${member.token}` } }
}

/** ホームの通知モーダルが出ていれば「今はしない」で閉じる */
export async function dismissNotificationModalIfShown(page: Page): Promise<void> {
  const button = page.getByRole('button', { name: '今はしない' })
  if (await button.isVisible({ timeout: 1500 }).catch(() => false)) {
    await button.click()
    await expect(button).toBeHidden()
  }
}

/** ログイン画面から UI でログインする */
export async function loginViaUi(page: Page, member: TestMember): Promise<void> {
  await page.goto('/login')
  await page.getByLabel('メールアドレス', { exact: true }).fill(member.email)
  await page.getByLabel('パスワード', { exact: true }).fill(member.password)
  await page.getByRole('button', { name: 'ログイン' }).click()
}

/** 「家族のタスク」などの箱（SectionBox）を見出しで特定する */
export function sectionBox(page: Page, title: string | RegExp) {
  return page.locator('section').filter({ has: page.getByRole('heading', { name: title }) }).last()
}

/** 「毎日の定期タスク」などの開閉できる箱（CollapsibleBox）をトグルボタンの文言で特定する */
export function collapsibleBox(page: Page, title: string) {
  return page.locator('section').filter({ has: page.getByRole('button', { name: new RegExp(`^${title}`) }) }).last()
}
