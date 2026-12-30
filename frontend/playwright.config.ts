import { defineConfig, devices } from '@playwright/test'

/** Real-app E2E only. Both browser and API must use the dedicated loopback fixture. */
function fixtureUrl(raw: string, name: string): URL {
  const url = new URL(raw)
  if (url.protocol !== 'http:' || !['127.0.0.1', 'localhost'].includes(url.hostname) ||
      url.pathname !== '/' || url.username || url.password || url.search || url.hash) {
    throw new Error(`${name} must be a local HTTP fixture origin; production URLs are forbidden`)
  }
  return url
}

const frontend = fixtureUrl(process.env.E2E_BASE_URL ?? 'http://127.0.0.1:13000', 'E2E_BASE_URL')
const backend = fixtureUrl(process.env.E2E_BACKEND_URL ?? 'http://127.0.0.1:18080', 'E2E_BACKEND_URL')

export default defineConfig({
  testDir: './e2e',
  // A dedicated family (tenant) per test; retain serial execution for server/DB fixture.
  fullyParallel: false,
  workers: 1,
  retries: 0,
  timeout: 30_000,
  expect: { timeout: 10_000 },
  reporter: [
    ['list'],
    ['html', { open: 'never', outputFolder: 'e2e-report' }],
    ['junit', { outputFile: 'e2e-results/junit.xml' }],
  ],
  outputDir: 'e2e-results',
  use: {
    baseURL: frontend.origin,
    ...devices['iPhone 13'],
    locale: 'ja-JP',
    timezoneId: 'Asia/Tokyo',
    screenshot: 'only-on-failure',
    trace: 'retain-on-failure',
    launchOptions: process.env.E2E_BROWSER ? { executablePath: process.env.E2E_BROWSER } : {},
  },
  projects: [{ name: 'mobile-chromium', use: { ...devices['iPhone 13'], defaultBrowserType: 'chromium' } }],
  webServer: {
    command: `npx vite --port ${frontend.port || 80} --host 127.0.0.1 --strictPort`,
    url: frontend.origin,
    env: { E2E_BACKEND_URL: backend.origin },
    reuseExistingServer: false,
    timeout: 60_000,
  },
})
