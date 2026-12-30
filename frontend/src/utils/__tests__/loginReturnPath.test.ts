import { describe, it, expect } from 'vitest'
import { getLoginReturnPath } from '../loginReturnPath'

const HOME = { pathname: '/', search: '', hash: '' }

describe('ログイン復帰先の許可契約', () => {
  it.each([
    '/', '/tasks', '/tasks/list', '/executions/completed', '/members', '/members/',
    '/members/00000000-0000-4000-8000-000000000001',
    '/members/00000000-0000-4000-8000-000000000001/completed',
  ])('実装済みの保護ルート %s を保持する', (pathname) => {
    expect(getLoginReturnPath({ from: { pathname } })).toEqual({ ...HOME, pathname })
  })

  it.each([null, undefined, 123, {}, { from: null }, { from: '/tasks' }, { from: { pathname: 7 } }])(
    'history stateの型が違う場合はホームを返す',
    (state) => expect(getLoginReturnPath(state)).toEqual(HOME)
  )

  it.each([
    '', 'tasks', 'https://example.invalid/tasks', '//', '//example.invalid/tasks',
    '/register', '/login', '/landing', '/unknown', '/api/member',
    '/members/a/unknown', '/tasks?tab=x', '/tasks//', '/members/../completed',
    '/members/' + 'x'.repeat(81),
  ])('許可された保護ルート以外はホームを返す', (pathname) => {
    expect(getLoginReturnPath({ from: { pathname } })).toEqual(HOME)
  })

  it('正規の深いリンクとquery/hashを別フィールドで維持する', () => {
    expect(getLoginReturnPath({ from: {
      pathname: '/members/member-1/completed',
      search: '?date=2026-12-30',
      hash: '#history',
    } })).toEqual({
      pathname: '/members/member-1/completed',
      search: '?date=2026-12-30',
      hash: '#history',
    })
  })

  it('80字のメンバーIDと2048字のqueryの境界は保持する', () => {
    const pathname = '/members/' + 'x'.repeat(80)
    const search = '?' + 'x'.repeat(2047)
    expect(getLoginReturnPath({ from: { pathname, search } })).toEqual({ ...HOME, pathname, search })
  })

  it('query/hashの型、先頭文字、長さが不正なら破棄する（保護ルートは保持）', () => {
    expect(getLoginReturnPath({ from: { pathname: '/tasks', search: 7, hash: '/other' } })).toEqual({ ...HOME, pathname: '/tasks' })
    expect(getLoginReturnPath({ from: { pathname: '/tasks', search: '?' + 'x'.repeat(2048), hash: '#ok' } })).toEqual({
      ...HOME, pathname: '/tasks', hash: '#ok',
    })
  })
})
