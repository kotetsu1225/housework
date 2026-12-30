import { afterEach, describe, expect, it, vi } from 'vitest'

describe('same-origin API cache and errors', () => {
  afterEach(() => {
    localStorage.clear()
    vi.unstubAllGlobals()
    vi.unstubAllEnvs()
    vi.resetModules()
  })

  async function setup(status: number, body: unknown) {
    vi.stubEnv('VITE_API_URL', '')
    const mock = vi.fn().mockResolvedValue(new Response(JSON.stringify(body), {
      status, headers: { 'Content-Type': 'application/json' },
    }))
    vi.stubGlobal('fetch', mock)
    const client = await import('../client')
    client.setStoredToken('synthetic-jwt')
    return { mock, client }
  }

  it('adds Authorization, uses relative /api, and forces no-store even if caller requests a cache', async () => {
    const {mock, client} = await setup(200, {name:'member'})
    expect(await client.apiClient('/member', {cache:'force-cache'})).toEqual({name:'member'})
    expect(mock).toHaveBeenCalledWith('/api/member', expect.objectContaining({
      cache:'no-store', headers:expect.objectContaining({Authorization:'Bearer synthetic-jwt'}),
    }))
  })

  it('removes old or invalid JWT on 401 without caching the response', async () => {
    const {mock, client} = await setup(401, {error:'expired'})
    await expect(client.apiGet('/member')).rejects.toMatchObject({status:401, isUnauthorized:true, message:'expired'})
    expect(client.getStoredToken()).toBeNull()
    expect(mock).toHaveBeenCalledWith('/api/member', expect.objectContaining({cache:'no-store'}))
  })

  it('preserves JWT and server error on 409, without cache', async () => {
    const {mock, client} = await setup(409, {error:'conflict'})
    await expect(client.apiPost('/member', {name:'a'})).rejects.toMatchObject({status:409,message:'conflict'})
    expect(client.getStoredToken()).toBe('synthetic-jwt')
    expect(mock).toHaveBeenCalledWith('/api/member', expect.objectContaining({cache:'no-store'}))
  })

  it('keeps old explicit Vercel/Railway origin available for rollback-only non-Hosting builds', async () => {
    vi.stubEnv('VITE_API_URL', 'https://legacy.invalid')
    const mock = vi.fn().mockResolvedValue(new Response('{}', {headers:{'Content-Type':'application/json'}}))
    vi.stubGlobal('fetch',mock)
    const client = await import('../client')
    await client.apiGet('/member')
    expect(mock).toHaveBeenCalledWith('https://legacy.invalid/api/member',expect.objectContaining({cache:'no-store'}))
  })
})
