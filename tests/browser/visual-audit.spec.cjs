// Opt-in computed-style audit across every page and merchant menu: ZM_VISUAL=1 npx playwright test tests/browser/visual-audit.spec.cjs
const fs = require('node:fs');
const path = require('node:path');
const { test } = require('./fixtures.cjs');

test.skip(!process.env.ZM_VISUAL, 'visual audit runs only with ZM_VISUAL=1');
const OUT = process.env.ZM_VISUAL_DIR || path.resolve(__dirname, '../../artifacts/ui-review');
const TAG = process.env.ZM_VISUAL_TAG || 'audit';
const results = [];

async function audit(page, label) {
  const data = await page.evaluate(() => {
    const parse = v => { const m = /rgba?\(([^)]+)\)/.exec(v || ''); return m ? m[1].split(',').map(Number) : null; };
    const lum = ([r, g, b]) => { const f = v => { v /= 255; return v <= 0.03928 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4); }; return 0.2126 * f(r) + 0.7152 * f(g) + 0.0722 * f(b); };
    const ratio = (a, b) => { const l1 = lum(a), l2 = lum(b); return (Math.max(l1, l2) + 0.05) / (Math.min(l1, l2) + 0.05); };
    const bgOf = el => { let e = el; while (e && e !== document.documentElement) { const cs = getComputedStyle(e); if (cs.backgroundImage !== 'none') return null; const p = parse(cs.backgroundColor); if (p && (p.length < 4 || p[3] > 0.99)) return p; e = e.parentElement; } return [255, 255, 255]; };
    const out = { nonGray: [], lowContrast: [], overflow: { sw: document.documentElement.scrollWidth, iw: window.innerWidth } };
    const skip = new Set(['IMG', 'VIDEO', 'CANVAS', 'PICTURE']);
    for (const el of document.querySelectorAll('body *')) {
      if (skip.has(el.tagName) || ['svg', 'path', 'rect', 'circle', 'line', 'polyline', 'polygon'].includes(el.tagName)) continue;
      if (el.closest('img,video,canvas,picture')) continue;
      const cs = getComputedStyle(el);
      if (cs.display === 'none' || cs.visibility === 'hidden' || Number(cs.opacity) === 0) continue;
      const r = el.getBoundingClientRect();
      if (!r.width || !r.height) continue;
      for (const prop of ['color', 'backgroundColor', 'borderTopColor', 'borderBottomColor', 'borderLeftColor', 'borderRightColor', 'outlineColor']) {
        const v = cs[prop];
        const p = parse(v);
        if (!p || (p.length >= 4 && p[3] === 0)) continue;
        if (Math.abs(p[0] - p[1]) > 2 || Math.abs(p[1] - p[2]) > 2) {
          if (out.nonGray.length < 25) out.nonGray.push({ tag: el.tagName.toLowerCase(), cls: (el.className || '').toString().slice(0, 60), prop, value: v, text: (el.textContent || '').trim().slice(0, 24) });
        }
      }
      if (el.children.length === 0 && el.textContent.trim()) {
        const fg = parse(cs.color); const bg = bgOf(el);
        if (fg && bg && (fg.length < 4 || fg[3] > 0.99)) {
          const size = parseFloat(cs.fontSize), bold = Number(cs.fontWeight) >= 700;
          const large = size >= 24 || (size >= 18.66 && bold);
          const cr = ratio(fg, bg);
          if (cr < (large ? 3 : 4.5) && out.lowContrast.length < 25) out.lowContrast.push({ text: el.textContent.trim().slice(0, 24), color: cs.color, bg: `rgb(${bg.slice(0, 3).join(',')})`, ratio: Math.round(cr * 100) / 100, size, bold });
        }
      }
    }
    return out;
  });
  results.push({ label, ...data });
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

function genericBody(p) {
  if (p.includes('admin/applications') || p.includes('admin/shops')) return { list: [], total: 0 };
  if (p.endsWith('/page') || p.includes('/list') || p.endsWith('/trend')) return { list: [], total: 0, pages: 0 };
  if (p === 'items/admin/stats/category-distribution') return [];
  if (p === 'items/admin/replenishment/overview') return { items: [], sales_quality: 'incomplete', default_policy: null };
  if (p === 'merchant/dashboard/today') return { todayOrders: 0, todaySales: 0, todayNewFans: 0, totalItems: 0 };
  if (p.endsWith('/stats') || p.endsWith('/overview') || p === 'merchant/profile') return {};
  return {};
}

const menus = ['dashboard', 'goods-list', 'goods-stock', 'goods-replenishment', 'goods-category', 'order-list',
  'coupon-list', 'seckill-item', 'seckill-coupon', 'comment-list', 'fans-list', 'fans-feed',
  'ai-model-system-images', 'ai-model-generate', 'ai-model-tasks', 'profit-stats', 'ai-stats', 'shop-profile', 'change-password'];

test('audit portal', async ({ app, page }) => {
  const shape = { list: [], total: 0, pages: 0 };
  app.on('GET', '/users/me', ({ respond }) => respond({ id: 20, userId: 20, username: '测试账户', phone: '13800138000', email: 't@e.com', balance: 10000 }));
  for (const p of ['/favorites', '/coupons/available', '/seckill/items', '/seckill/coupons', '/items/outfit/history']) app.on('GET', p, ({ respond }) => respond([]));
  for (const p of ['/orders/user/page', '/orders/user/trash', '/shop/follow/feed', '/shop/follow/list', '/browse-history/page']) app.on('GET', p, ({ respond }) => respond(shape));
  app.on('GET', '/shop/onboarding', ({ respond }) => respond({}));
  for (const [name, url] of portalPages) {
    await page.goto(url);
    await page.waitForLoadState('networkidle').catch(() => {});
    await page.waitForTimeout(300);
    await audit(page, `portal-${name}`);
  }
});

test('audit merchant menus', async ({ app, page }) => {
  await page.route('**/api/**', async route => {
    const req = route.request();
    const p = new URL(req.url()).pathname.replace(/^\/api\//, '');
    if (req.method() !== 'GET') return route.continue();
    return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(genericBody(p)) });
  }).catch(() => {});
  await page.goto('/admin/index.html');
  await page.waitForLoadState('networkidle').catch(() => {});
  for (const menu of menus) {
    await page.evaluate(key => { document.querySelector('#app').__vue__.currentMenu = key; }, menu);
    await page.waitForTimeout(350);
    await audit(page, `merchant-${menu}`);
  }
});

test('audit legacy admin', async ({ app, page }) => {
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
  for (const [name, url] of [['login', '/legacy-admin/login.html'], ['users', '/legacy-admin/users.html'], ['items', '/legacy-admin/items.html'], ['governance', '/legacy-admin/governance.html']]) {
    await page.goto(url);
    await page.waitForLoadState('networkidle').catch(() => {});
    await page.waitForTimeout(300);
    await audit(page, `legacy-${name}`);
  }
});

test.afterAll(() => {
  fs.mkdirSync(OUT, { recursive: true });
  fs.writeFileSync(path.join(OUT, `${TAG}-audit-${process.pid}.json`), JSON.stringify(results, null, 2));
});
