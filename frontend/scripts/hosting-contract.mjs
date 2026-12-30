/** Local-only model of the checked-in Hosting rules; not the Firebase emulator/CDN. */
import { readFile, stat } from 'node:fs/promises'
import { matchesGlob, resolve, extname } from 'node:path'
import { createServer } from 'node:http'
import assert from 'node:assert/strict'

export function matches(rule, pathname) {
  if (rule.regex) return new RegExp('^(?:' + rule.regex + ')$').test(pathname)
  const negated = rule.source.startsWith('!')
  const matched = matchesGlob(pathname, negated ? rule.source.slice(1) : rule.source)
  return negated ? !matched : matched
}

export const config = JSON.parse(await readFile(new URL('../firebase.json', import.meta.url), 'utf8')).hosting
export const findRewrite = pathname => config.rewrites.find(r => matches(r, pathname))
export function responseHeaders(pathname) {
  return Object.fromEntries(config.headers.filter(r => matches(r, pathname)).flatMap(r => r.headers.map(h => [h.key, h.value])))
}

export async function fixtureServer() {
  const dist = resolve('dist')
  const mime = { '.html':'text/html', '.js':'text/javascript', '.css':'text/css', '.json':'application/json', '.svg':'image/svg+xml', '.png':'image/png', '.woff2':'font/woff2' }
  const server = createServer(async (req, res) => {
    try {
      const path = new URL(req.url, 'http://127.0.0.1').pathname
      const headers = responseHeaders(path)
      for (const [key, value] of Object.entries(headers)) res.setHeader(key, value)
      const fullPath = resolve(dist, '.' + path)
      assert(fullPath === dist || fullPath.startsWith(dist + '/'))
      const file = (await stat(fullPath).catch(() => null))?.isFile() ? fullPath : null
      const rewrite = file ? null : findRewrite(path)
      if (rewrite?.run) {
        // Synthetic API statuses and authorization echo only. Never connects to GCP.
        res.setHeader('Content-Type', 'application/json')
        if (req.method === 'OPTIONS') { res.statusCode = 204; return res.end() }
        res.statusCode = req.headers.authorization ? 409 : 401
        return res.end(JSON.stringify({ error: 'fixture', authorization: req.headers.authorization ?? null }))
      }
      const target = file || (rewrite?.destination ? resolve(dist, '.' + rewrite.destination) : null)
      if (!target) { res.statusCode = 404; return res.end('Not found') }
      res.setHeader('Content-Type', mime[extname(target)] || 'application/octet-stream')
      res.end(await readFile(target))
    } catch (error) {
      res.statusCode = 500
      res.end(String(error))
    }
  })
  await new Promise((resolve, reject) => {
    server.once('error', reject)
    server.listen(0, '127.0.0.1', resolve)
  })
  return { server, origin: 'http://127.0.0.1:' + server.address().port }
}
