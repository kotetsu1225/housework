/**
 * 家族 A/B は別 tenant。単に存在しない ID を試すのではなく、B で実在し
 * B からアクセス可能なデータを A の認証で読み書きできないことを検証する。
 */
import { test, expect } from '@playwright/test'
import { authed, buildTaskRequest, createTask, findTodayExecution, setupFamily, useSession, uniq } from '../helpers'

test.describe('異常系 / 他家族の隔離', () => {
  test('A-TENANT-1 別家族のメンバー・タスク・実行はAPI/UIに見えず、直接IDでも読み書きできない', async ({ page, request }) => {
    const a = await setupFamily(request, { prefix: 'familyA' })
    const b = await setupFamily(request, { prefix: 'familyB' })
    expect(a.tenantId).not.toBe(b.tenantId)
    const aTask = await createTask(request, a, { name: uniq('Aの家事') })
    const bTask = await createTask(request, b, { name: uniq('Bの秘密') })
    const bExecution = await findTodayExecution(request, b, bTask.name)

    for (const [member, task] of [[a, aTask], [b, bTask]] as const) {
      const members = await request.get('/api/member', authed(member))
      expect(members.status()).toBe(200)
      expect((await members.json()).members.map((m: { id: string }) => m.id)).toEqual([member.id])
      const tasks = await request.get('/api/task-definitions', authed(member))
      expect(tasks.status()).toBe(200)
      expect((await tasks.json()).taskDefinitions.map((t: { id: string }) => t.id)).toEqual([task.id])
    }

    for (const path of [
      `/api/member/${b.id}`,
      `/api/task-definitions/${bTask.id}`,
      `/api/task-executions/${bExecution.taskExecutionId}`,
    ]) {
      expect((await request.get(path, authed(b))).status(), `B own path: ${path}`).toBe(200)
      expect((await request.get(path, authed(a))).status(), `A blocked: ${path}`).toBe(404)
    }

    const memberUpdate = await request.post(`/api/member/${b.id}/update`, {
      ...authed(a), data: { name: 'hijacked', familyRole: 'SISTER' },
    })
    expect(memberUpdate.status()).toBe(400)
    const taskUpdate = await request.post(`/api/task-definitions/${bTask.id}/update`, {
      ...authed(a), data: { name: 'hijacked', point: 999 },
    })
    expect(taskUpdate.status()).toBe(400)
    const taskDelete = await request.post(`/api/task-definitions/${bTask.id}/delete`, {
      ...authed(a), data: {},
    })
    expect(taskDelete.status()).toBe(400)
    const start = await request.post(`/api/task-executions/${bExecution.taskExecutionId}/start`, {
      ...authed(a), data: { memberIds: [a.id] },
    })
    expect(start.status()).toBe(400)

    // 拒否された変更が B のデータに反映されていないことも観測する。
    const memberAfter = await request.get(`/api/member/${b.id}`, authed(b))
    expect(memberAfter.status()).toBe(200)
    expect(await memberAfter.json()).toMatchObject({ id: b.id, name: b.name, familyRole: b.role })
    const taskAfter = await request.get(`/api/task-definitions/${bTask.id}`, authed(b))
    expect(taskAfter.status()).toBe(200)
    expect(await taskAfter.json()).toMatchObject({ id: bTask.id, name: bTask.name })
    expect((await findTodayExecution(request, b, bTask.name)).status).toBe('NOT_STARTED')

    await useSession(page, a)
    await page.goto('/members')
    await expect(page.getByRole('button', { name: `${a.name}の詳細を見る` })).toBeVisible()
    await expect(page.getByRole('button', { name: `${b.name}の詳細を見る` })).toHaveCount(0)
    await page.goto('/tasks/list')
    await expect(page.getByText(aTask.name)).toBeVisible()
    await expect(page.getByText(bTask.name)).toHaveCount(0)
    await page.goto('/')
    await expect(page.getByRole('button', { name: new RegExp(aTask.name) })).toBeVisible()
    await expect(page.getByRole('button', { name: new RegExp(bTask.name) })).toHaveCount(0)
    await page.goto(`/members/${b.id}`)
    await expect(page.getByRole('alert')).toContainText('メンバーが見つかりませんでした')
  })

  test('A-TENANT-2 自家族のタスクに他家族のメンバーをowner/担当者指定できない', async ({ request }) => {
    const a = await setupFamily(request, { prefix: 'ownerA' })
    const b = await setupFamily(request, { prefix: 'ownerB' })
    expect(a.tenantId).not.toBe(b.tenantId)
    const unauthorizedName = uniq('別家族owner')
    const create = await request.post('/api/task-definitions/create', {
      ...authed(a),
      data: buildTaskRequest({ name: unauthorizedName, scope: 'PERSONAL', ownerMemberId: b.id, point: 0 }),
    })
    expect(create.status()).toBe(400)
    const list = await request.get('/api/task-definitions', authed(a))
    expect(list.status()).toBe(200)
    expect((await list.json()).taskDefinitions).toEqual([])

    const ownTask = await createTask(request, a, { name: uniq('自家族') })
    const ownExecution = await findTodayExecution(request, a, ownTask.name)
    for (const action of ['start', 'assign']) {
      const res = await request.post(`/api/task-executions/${ownExecution.taskExecutionId}/${action}`, {
        ...authed(a), data: { memberIds: [b.id] },
      })
      expect(res.status(), action).toBe(400)
    }
    expect((await findTodayExecution(request, a, ownTask.name)).status).toBe('NOT_STARTED')
  })
})
