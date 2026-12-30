import test from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import vm from 'node:vm'
import { config, findRewrite, responseHeaders } from './hosting-contract.mjs'
import { assertSameOriginEnv, immutableAsset } from './hosting-build.mjs'

test('Cloud Run API rewrite precedes SPA and covers base and nested requests', () => {
  assert.deepEqual(config.rewrites[0].run, {serviceId:'housework-api', region:'asia-northeast1'})
  for (const path of ['/api','/api/','/api/member','/api/internal']) {
    assert.deepEqual(findRewrite(path)?.run, config.rewrites[0].run)
    assert.equal(responseHeaders(path)['Cache-Control'], 'private, no-store')
  }
  for (const path of ['/', '/members', '/login', '/not-found', '/apiary']) {
    assert.equal(findRewrite(path)?.destination, '/index.html', path)
    assert.match(responseHeaders(path)['Cache-Control'], /no-cache/)
  }
  for (const path of ['/internal','/internal/','/internal/relay','/assets/missing.js']) {
    assert.equal(findRewrite(path), undefined, path)
  }
})
test('revalidate index/SW/manifest and cache only hashed asset paths', () => {
  for (const path of ['/index.html','/sw.js','/manifest.json','/icons/icon-192x192.png']) {
    assert.match(responseHeaders(path)['Cache-Control'], /no-cache/)
  }
  for (const path of ['/assets/index-aBc_D123.js','/assets/styles-12345678.css']) {
    assert(immutableAsset.test(path))
    assert.match(responseHeaders(path)['Cache-Control'], /31536000, immutable/)
  }
  assert(!immutableAsset.test('/assets/plain.js'))
  assert.equal(responseHeaders('/assets/plain.js')['Cache-Control'], undefined)
})
test('hosting build rejects every nonempty legacy or malformed API env', () => {
  assert.doesNotThrow(() => assertSameOriginEnv({}))
  assert.doesNotThrow(() => assertSameOriginEnv({VITE_API_URL:''}))
  for (const input of ['/api','https://old.example','//old.example',' ']) {
    assert.throws(() => assertSameOriginEnv({VITE_API_URL:input}), /same-origin/)
  }
})
test('manifest keeps root app identity and scope', async () => {
  const manifest = JSON.parse(await readFile(new URL('../public/manifest.json', import.meta.url), 'utf8'))
  assert.equal(manifest.start_url, '/')
  assert.equal(manifest.scope, '/')
})
test('notification click navigates same-origin existing window to root; foreign windows ignored', async () => {
  const code = await readFile(new URL('../public/sw.js', import.meta.url),'utf8')
  const events = new Map()
  const calls = []
  let windows = [
    {url:'https://bad.example/?https://app.example', focus:() => calls.push('wrong')},
    {url:'https://app.example/members', navigate:async (path) => {
      calls.push(path); return {focus:async()=>calls.push('focus')}
    }}
  ]
  const self = {
    location:{origin:'https://app.example'},
    addEventListener:(name, fn)=>events.set(name,fn),
    clients:{matchAll:async()=>windows, openWindow:async(path)=>calls.push('open:'+path)}
  }
  vm.runInNewContext(code, {self, URL, console})
  const click = async () => {
    let promise
    events.get('notificationclick')({notification:{close:()=>calls.push('close')},waitUntil:p=>{promise=p}})
    await promise
  }
  await click()
  assert.deepEqual(calls,['close','/','focus'])
  windows = [windows[0]]
  calls.length=0
  await click()
  assert.deepEqual(calls,['close','open:/'])
})
