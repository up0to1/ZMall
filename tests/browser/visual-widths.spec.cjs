// Opt-in width sweep: ZM_VISUAL=1 npx playwright test tests/browser/visual-widths.spec.cjs
const fs = require('node:fs');
const path = require('node:path');
const { test } = require('./fixtures.cjs');

test.skip(!process.env.ZM_VISUAL, 'width sweep runs only with ZM_VISUAL=1');
const OUT = process.env.ZM_VISUAL_DIR || path.resolve(__dirname, '../../artifacts/ui-review');
const TAG = process.env.ZM_VISUAL_TAG || 'widths';
const WIDTHS = [[320, 800], [375, 812], [768, 1024], [1280, 900], [1440, 900]];
const results = [];

async function check(page, label) {
  const m = await page.evaluate(() => ({ sw: document.documentElement.scrollWidth, iw: window.innerWidth }));
  if (m.sw > m.iw + 1) results.push({ label, sw: m.sw, iw: m.iw });
}

const portalPages = [
  ['home', '/index.html'], ['search', '/search.html?key=衬衫'], ['item-detail', '/item-detail.html?id=9'],
  ['cart', '/cart.html'], ['order-confirm', '/order-confirm.html?id=9'], ['pay', '/pay.html?id=9001'],
  ['paysuccess', '/paysuccess.html?orderId=9001'], ['login', '/login.html'], ['register', '/register.html'],
  ['profile', '/profile.html'], ['order', '/order.html'], ['trash', '/trash.html'], ['coupon-center', '/coupon-center.html'],
  ['seckill', '/seckill-index.html'], ['follow-feed', '/follow-feed.html'], ['browse-history', '/browse-history.html'],
  ['wardrobe', '/wardrobe.html'], ['wardrobe-upload', '/wardrobe-upload.html'], ['outfit-agent', '/outfit-agent.html'],
  ['outfit-product', '/outfit-product.html?id=9'], ['outfit-result', '/outfit-result.html'], ['outfit-history', '/outfit-history.html'],
  ['merchant-application', '/merchant-application.html'],
];
const menus = ['dashboard', 'goods-list', 'goods-stock', 'goods-replenishment', 'goods-category', 'order-list',
  'coupon-list', 'seckill-item', 'seckill-coupon', 'comment-list', 'fans-list', 'fans-feed',
  'ai-model-system-images', 'ai-model-generate', 'ai-model-tasks', 'profit-stats', 'ai-stats', 'shop-profile', 'change-password'];

function genericBody(p) {
  if (p.includes('admin/applications') || p.includes('admin/shops')) return { list: [], total: 0 };
  if (p.endsWith('/page') || p.includes('/list') || p.endsWith('/trend')) return { list: [], total: 0, pages: 0 };
  if (p === 'items/admin/replenishment/overview') return { items: [], sales_quality: 'incomplete', default_policy: null };
  if (p === 'merchant/dashboard/today') return { todayOrders: 0, todaySales: 0, todayNewFans: 0, totalItems: 0 };
  return {};
}

test('portal width sweep', async ({ app, page }) => {
  test.setTimeout(600000);
  const shape = { list: [], total: 0, pages: 0 };
  app.on('GET', '/users/me', ({ respond }) => respond({ id: 20, userId: 20, username: '测试账户', phone: '13800138000', email: 't@e.com', balance: 10000 }));
  for (const p of ['/favorites', '/coupons/available', '/seckill/items', '/seckill/coupons', '/items/outfit/history']) app.on('GET', p, ({ respond }) => respond([]));
  for (const p of ['/orders/user/page', '/orders/user/trash', '/shop/follow/feed', '/shop/follow/list', '/browse-history/page']) app.on('GET', p, ({ respond }) => respond(shape));
  app.on('GET', '/shop/onboarding', ({ respond }) => respond({}));
  for (const [w, h] of WIDTHS) {
    await page.setViewportSize({ width: w, height: h });
    for (const [name, url] of portalPages) {
      await page.goto(url);
      await page.waitForLoadState('networkidle').catch(() => {});
      await page.waitForTimeout(200);
      await check(page, `portal-${name}@${w}`);
    }
  }
});

test('merchant width sweep', async ({ app, page }) => {
  test.setTimeout(600000);
  await page.route('**/api/**', async route => {
    const req = route.request();
    const p = new URL(req.url()).pathname.replace(/^\/api\//, '');
    if (req.method() !== 'GET') return route.continue();
    return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(genericBody(p)) });
  }).catch(() => {});
  for (const [w, h] of WIDTHS) {
    await page.setViewportSize({ width: w, height: h });
    await page.goto('/admin/index.html');
    await page.waitForLoadState('networkidle').catch(() => {});
    for (const menu of menus) {
      await page.evaluate(key => { document.querySelector('#app').__vue__.currentMenu = key; }, menu);
      await page.waitForTimeout(250);
      await check(page, `merchant-${menu}@${w}`);
    }
  }
});

test('legacy admin width sweep', async ({ app, page }) => {
  test.setTimeout(600000);
  await page.addInitScript(() => {
    sessionStorage.setItem('zmall-platform-token', 'visual');
    sessionStorage.setItem('zmall-platform-user', JSON.stringify({ id: 1, username: '平台管理员' }));
  });
  await page.route('**/api/**', async route => {
    const req = route.request();
    const p = new URL(req.url()).pathname.replace(/^\/api\//, '');
    if (req.method() !== 'GET') return route.continue();
    return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(genericBody(p)) });
  }).catch(() => {});
  for (const [w, h] of WIDTHS) {
    await page.setViewportSize({ width: w, height: h });
    for (const [name, url] of [['login', '/legacy-admin/login.html'], ['users', '/legacy-admin/users.html'], ['items', '/legacy-admin/items.html'], ['governance', '/legacy-admin/governance.html']]) {
      await page.goto(url);
      await page.waitForLoadState('networkidle').catch(() => {});
      await page.waitForTimeout(250);
      await check(page, `legacy-${name}@${w}`);
    }
  }
});

test.afterAll(() => {
  fs.mkdirSync(OUT, { recursive: true });
  fs.writeFileSync(path.join(OUT, `${TAG}-widths-${process.pid}.json`), JSON.stringify(results, null, 2));
});
