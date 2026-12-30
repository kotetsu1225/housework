/** Checks actual Firebase static Hosting rule evaluation, never a live project/Run endpoint.
 * Invoke only with firebase emulators:exec --project demo-housework --only hosting.
 * Cloud Run rewrite endpoints aren't emulated, so API behavior is validated separately.
 */
import assert from 'node:assert/strict'
import { readdir } from 'node:fs/promises'
const origin = 'http://127.0.0.1:5000'
for (const path of ['/', '/members', '/login', '/new-SPA-route', '/index.html']) {
  const response = await fetch(origin + path, {redirect:'error'})
  assert.equal(response.status,200,path)
  assert.match(response.headers.get('content-type') || '',/text\/html/ ,path)
  assert.match(response.headers.get('cache-control') || '',/no-cache/,path)
}
for (const path of ['/sw.js','/manifest.json']) {
  const response = await fetch(origin + path, {redirect:'error'})
  assert.equal(response.status,200,path)
  assert.match(response.headers.get('cache-control') || '',/no-cache/,path)
}
for (const asset of await readdir('dist/assets')) {
  const response = await fetch(origin + '/assets/' + asset, {redirect:'error'})
  assert.equal(response.status,200,asset)
  assert.match(response.headers.get('cache-control') || '',/max-age=31536000, immutable/,asset)
}
for (const path of ['/internal','/internal/relay','/assets/missing.js']) {
  assert.equal((await fetch(origin + path, {redirect:'error'})).status,404,path)
}
console.log('PASS: actual Firebase Hosting emulator SPA rewrites, exclusions and static cache headers (demo project, no Cloud Run access)')
