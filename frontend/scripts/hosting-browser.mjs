/** Local production bundle browser contract, no real API or Firebase traffic. */
import { chromium } from 'playwright'
import assert from 'node:assert/strict'
import { fixtureServer } from './hosting-contract.mjs'

const {server, origin} = await fixtureServer()
let browser
try {
  browser = await chromium.launch(process.env.E2E_BROWSER ? {executablePath:process.env.E2E_BROWSER} : {})
  const context = await browser.newContext()
  const page = await context.newPage()
  await page.goto(origin + '/members')
  await page.waitForURL(/\/login(?:\?.*)?$/)
  await page.reload()
  await page.getByRole('button', {name:'ログイン'}).waitFor()
  await page.goto(origin + '/not-a-page')
  await page.getByRole('heading', {name:'ページが見つかりません'}).waitFor()
  const worker = await page.evaluate(async () => {
    const reg = await navigator.serviceWorker.register('/sw.js',{scope:'/'})
    await navigator.serviceWorker.ready
    await reg.update()
    return {scope:reg.scope, path:new URL(reg.active.scriptURL).pathname}
  })
  assert.deepEqual(worker,{scope:origin+'/',path:'/sw.js'})
  const api = await page.evaluate(async () => {
    const unauthenticated = await fetch('/api/member')
    const authenticated = await fetch('/api/member',{headers:{Authorization:'Bearer synthetic'}})
    const preflight = await fetch('/api/member',{method:'OPTIONS'})
    return {
      statuses:[unauthenticated.status,authenticated.status,preflight.status],
      auth:(await authenticated.json()).authorization,
      cache:authenticated.headers.get('cache-control'),
      storage:await caches.keys()
    }
  })
  assert.deepEqual(api.statuses,[401,409,204])
  assert.equal(api.auth,'Bearer synthetic')
  assert.equal(api.cache,'private, no-store')
  assert.deepEqual(api.storage,[])
  for (const path of ['/internal','/internal/relay','/assets/nonexistent.js']) {
    assert.equal((await context.request.get(origin+path)).status(),404)
  }
  await context.setOffline(true)
  assert(await page.evaluate(async()=>{try{await fetch('/api/member');return false}catch{return true}}))
  await context.setOffline(false)
  assert.equal(await page.evaluate(async()=>(await fetch('/api/member')).status),401)
  console.log('PASS: deep link, reload, SPA 404, SW update/scope, authorization/401/409/OPTIONS, no cache, internal/static 404, offline/reconnect')
} finally {
  await browser?.close()
  await new Promise(resolve=>server.close(resolve))
}
