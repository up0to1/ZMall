const { defineConfig, devices } = require('@playwright/test');
const launchOptions = process.env.PLAYWRIGHT_EXECUTABLE_PATH
  ? { executablePath: process.env.PLAYWRIGHT_EXECUTABLE_PATH }
  : { channel: process.env.PLAYWRIGHT_CHANNEL || (process.platform === 'win32' ? 'msedge' : undefined) };

module.exports = defineConfig({
  testDir: './tests/browser',
  testMatch: '**/*.spec.cjs',
  fullyParallel: true,
  forbidOnly: !!process.env.CI,
  retries: process.env.CI ? 1 : 0,
  workers: 2,
  timeout: 30000,
  expect: { timeout: 7000 },
  reporter: [
    ['list'],
    ['json', { outputFile: 'artifacts/frontend/browser-results.json' }],
    ['html', { open: 'never', outputFolder: 'artifacts/frontend/report' }]
  ],
  outputDir: 'artifacts/frontend/results',
  globalSetup: require.resolve('./tests/browser/setup.cjs'),
  use: {
    baseURL: 'http://127.0.0.1:18910',
    launchOptions,
    trace: 'retain-on-failure',
    screenshot: 'only-on-failure'
  },
  projects: [
    { name: 'desktop', use: { ...devices['Desktop Chrome'], viewport: { width: 1280, height: 900 } } },
    { name: 'mobile', use: { ...devices['Desktop Chrome'], viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true } }
  ]
});
