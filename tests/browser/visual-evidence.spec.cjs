// Opt-in visual evidence capture: ZM_VISUAL=1 npx playwright test tests/browser/visual-evidence.spec.cjs
// Kept out of the default suite so screenshots never gate functional CI.
const path = require('node:path');
const { test, expect } = require('./fixtures.cjs');

const OUT = process.env.ZM_VISUAL_DIR || path.resolve(__dirname, '../../artifacts/ui-review');

test.skip(!process.env.ZM_VISUAL, 'visual evidence runs only with ZM_VISUAL=1');

const portalPages = [
  ['home', '/index.html'],
  ['search', '/search.html?key=衬衫'],
  ['item-detail', '/item-detail.html?id=9'],
  ['cart', '/cart.html'],
  ['order-confirm', '/order-confirm.html?id=9'],
  ['pay', '/pay.html?id=9001'],
  ['paysuccess', '/paysuccess.html?orderId=9001'],
  ['login', '/login.html'],
  ['register', '/register.html'],
  ['profile', '/profile.html'],
  ['order', '/order.html'],
  ['trash', '/trash.html'],
  ['coupon-center', '/coupon-center.html'],
  ['seckill', '/seckill-index.html'],
  ['follow-feed', '/follow-feed.html'],
  ['browse-history', '/browse-history.html'],
  ['wardrobe', '/wardrobe.html'],
  ['wardrobe-upload', '/wardrobe-upload.html'],
  ['outfit-agent', '/outfit-agent.html'],
  ['outfit-product', '/outfit-product.html?id=9'],
  ['outfit-result', '/outfit-result.html'],
  ['outfit-history', '/outfit-history.html'],
  ['merchant-application', '/merchant-application.html'],
];

const merchantMenus = [
  'dashboard', 'goods-list', 'goods-stock', 'goods-replenishment', 'goods-category',
  'order-list', 'coupon-list', 'seckill-item', 'seckill-coupon', 'comment-list',
  'fans-list', 'fans-feed', 'ai-model-system-images', 'ai-model-generate', 'ai-model-tasks',
  'profit-stats', 'ai-stats', 'shop-profile', 'change-password',
];

function genericBody(pathname) {
  if (pathname.includes('admin/applications') || pathname.includes('admin/shops')) return { list: [], total: 0 };
  if (pathname.endsWith('/page') || pathname.includes('/list') || pathname.endsWith('/trend')) {
    return { list: [], total: 0, pages: 0 };
  }
  if (pathname === 'items/admin/stats/category-distribution') return [];
  if (pathname === 'items/admin/replenishment/overview') return { items: [], sales_quality: 'incomplete', default_policy: null };
  if (pathname === 'merchant/dashboard/today') return { todayOrders: 0, todaySales: 0, todayNewFans: 0, totalItems: 0 };
  if (pathname.endsWith('/stats') || pathname.endsWith('/overview') || pathname === 'merchant/profile') return {};
  if (pathname.includes('/list') || pathname.includes('/trend') || pathname.includes('/top-items')
      || pathname.endsWith('/low') || pathname.endsWith('/addresses') || pathname.endsWith('/rating-dist')) return [];
  return {};
}

async function settle(page) {
  await page.waitForLoadState('networkidle').catch(() => {});
  await page.waitForTimeout(350);
}

const fs = require('node:fs');
const overflow = [];
async function shot(page, label) {
  const tag = process.env.ZM_VISUAL_TAG || 'baseline';
  const name = `${tag}-${label}.png`;
  await page.screenshot({ path: path.join(OUT, name), fullPage: true });
  const m = await page.evaluate(() => ({ sw: document.documentElement.scrollWidth, iw: window.innerWidth }));
  if (m.sw > m.iw + 1) overflow.push(`${label}: ${m.sw} > ${m.iw}`);
}
test.afterAll(() => {
  fs.mkdirSync(OUT, { recursive: true });
  fs.writeFileSync(path.join(OUT, `${process.env.ZM_VISUAL_TAG || 'baseline'}-overflow-${process.pid}.json`), JSON.stringify(overflow, null, 2));
});

test.describe('visual evidence', () => {
  test('portal pages', async ({ app, page }) => {
    const pageShape = { list: [], total: 0, pages: 0 };
    app.on('GET', '/users/me', ({ respond }) => respond({ id: 20, userId: 20, username: '测试账户', phone: '13800138000', email: 'test@example.com', balance: 10000 }));
    app.on('GET', '/favorites', ({ respond }) => respond([]));
    app.on('GET', '/orders/user/page', ({ respond }) => respond(pageShape));
    app.on('GET', '/orders/user/trash', ({ respond }) => respond(pageShape));
    app.on('GET', '/coupons/available', ({ respond }) => respond([]));
    app.on('GET', '/seckill/items', ({ respond }) => respond([]));
    app.on('GET', '/seckill/coupons', ({ respond }) => respond([]));
    app.on('GET', '/shop/follow/feed', ({ respond }) => respond(pageShape));
    app.on('GET', '/shop/follow/list', ({ respond }) => respond(pageShape));
    app.on('GET', '/browse-history/page', ({ respond }) => respond(pageShape));
    app.on('GET', '/items/outfit/history', ({ respond }) => respond([]));
    app.on('GET', '/shop/onboarding', ({ respond }) => respond({}));
    for (const [name, url] of portalPages) {
      await page.goto(url);
      await settle(page);
      await shot(page, `portal-${name}-${page.viewportSize().width}`);
    }
  });

  test('legacy admin pages', async ({ app, page }) => {
    await page.addInitScript(() => {
      sessionStorage.setItem('zmall-platform-token', 'visual-fixture');
      sessionStorage.setItem('zmall-platform-user', JSON.stringify({ id: 1, username: '平台管理员' }));
    });
    await page.route('**/api/**', async route => {
      const request = route.request();
      const pathname = new URL(request.url()).pathname.replace(/^\/api\//, '');
      if (request.method() !== 'GET') return route.continue();
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(genericBody(pathname)) });
    }).catch(() => {});
    for (const [name, url] of [['login', '/legacy-admin/login.html'], ['users', '/legacy-admin/users.html'], ['items', '/legacy-admin/items.html'], ['governance', '/legacy-admin/governance.html']]) {
      await page.goto(url);
      await settle(page);
      await shot(page, `legacy-admin-${name}-${page.viewportSize().width}`);
    }
  });

  test('merchant workbench menus', async ({ app, page }) => {
    await page.route('**/api/**', async route => {
      const request = route.request();
      const pathname = new URL(request.url()).pathname.replace(/^\/api\//, '');
      if (request.method() !== 'GET') return route.continue();
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(genericBody(pathname)) });
    }).catch(() => {});
    await page.goto('/admin/index.html');
    await settle(page);
    await shot(page, `merchant-dashboard-${page.viewportSize().width}`);
    for (const menu of merchantMenus) {
      await page.evaluate(key => {
        const vm = document.querySelector('#app').__vue__;
        vm.currentMenu = key;
      }, menu);
      await settle(page);
      await shot(page, `merchant-${menu}-${page.viewportSize().width}`);
    }
  });
});
