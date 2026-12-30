/** Firebase Hosting must not point clients at the old Vercel/Railway origin. */
import { loadEnv, build } from 'vite'
import { readdir, stat } from 'node:fs/promises'
import { resolve } from 'node:path'
import { spawnSync } from 'node:child_process'

export function assertSameOriginEnv(env) {
  if (env.VITE_API_URL !== undefined && env.VITE_API_URL !== '') {
    throw new Error('Firebase Hosting requires VITE_API_URL to be absent or empty (same-origin /api).')
  }
}

// Covers only the Vite-generated flat, content-hashed asset output.
export const immutableAsset = /^\/assets\/[^/]+-[A-Za-z0-9_-]{8,}\.[A-Za-z0-9]+$/

export async function verifyOutput(dist) {
  const assetDir = resolve(dist, 'assets')
  const files = await readdir(assetDir, { withFileTypes: true })
  if (files.length === 0 || files.some(f => !f.isFile() || !immutableAsset.test('/assets/' + f.name))) {
    throw new Error('dist/assets must contain only hashed output files')
  }
  for (const name of ['index.html', 'sw.js', 'manifest.json']) {
    if (!(await stat(resolve(dist, name))).isFile()) throw new Error('Missing required file: ' + name)
  }
  for (const reserved of ['api', 'internal']) {
    if ((await readdir(dist)).includes(reserved)) throw new Error('Static content must not occupy /' + reserved)
  }
}

export async function main() {
  // Vite loads .env, .env.local and .env.production(.local), respecting process env.
  assertSameOriginEnv(loadEnv('production', process.cwd(), 'VITE_'))
  const tsc = spawnSync(process.execPath, ['node_modules/typescript/bin/tsc'], { stdio: 'inherit' })
  if (tsc.error || tsc.status !== 0) throw new Error('TypeScript compilation failed')
  await build({ mode: 'production' })
  await verifyOutput(resolve('dist'))
}

if (process.argv[1] && resolve(process.argv[1]) === resolve(new URL(import.meta.url).pathname)) {
  await main()
}
