// Opt-in component/state evidence: ZM_VISUAL=1 npx playwright test tests/browser/visual-states.spec.cjs
const path = require('node:path');
const { test } = require('./fixtures.cjs');

const OUT = process.env.ZM_VISUAL_DIR || path.resolve(__dirname, '../../artifacts/ui-review');
test.skip(!process.env.ZM_VISUAL, 'visual states run only with ZM_VISUAL=1');

const TAG = process.env.ZM_VISUAL_TAG || 'states';
const shot = (page, name) => page.screenshot({ path: path.join(OUT, `${TAG}-${name}.png`), fullPage: true });

test('merchant dashboard with data', async ({ app, page }) => {
  await page.route('**/api/**', async route => {
    const req = route.request();
    const p = new URL(req.url()).pathname.replace(/^\/api\//, '');
    const body = {
      'merchant/dashboard/today': { todayOrders: 42, todaySales: 1286000, todayNewFans: 7, totalItems: 36 },
      'merchant/dashboard/sales': [
        { date: '11-12', sales: 820000, orders: 9 }, { date: '11-13', sales: 960000, orders: 12 },
        { date: '11-14', sales: 740000, orders: 7 }, { date: '11-15', sales: 1180000, orders: 15 },
        { date: '11-16', sales: 1320000, orders: 18 }, { date: '11-17', sales: 1080000, orders: 14 },
        { date: '11-18', sales: 1286000, orders: 42 }
      ],
      'items/admin/stats/category-distribution': [
        { name: '上衣', itemCount: 18 }, { name: '下装', itemCount: 12 },
        { name: '鞋', itemCount: 6 }, { name: '配饰', itemCount: 4 }
      ],
      'merchant/dashboard/top-items': [
        { name: '测试棉质衬衫', sold: 88 }, { name: '羊毛混纺大衣', sold: 64 },
        { name: '直筒牛仔裤', sold: 51 }, { name: '真丝方巾', sold: 33 }
      ],
      'orders/merchant/stats': { todayNew: 42, pendingShip: 8, shipped: 20, refunding: 2, statusDistribution: { 1: 6, 2: 8, 3: 12, 4: 10, 5: 4, 6: 2 } },
      'merchant/dashboard/seckill': [
        { itemName: '测试棉质衬衫', totalStock: 100, soldCount: 62, sellOutRate: 62 },
        { itemName: '直筒牛仔裤', totalStock: 80, soldCount: 21, sellOutRate: 26 }
      ]
    }[p];
    if (body === undefined) return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(body) });
  });
  await page.goto('/admin/index.html');
  await page.waitForLoadState('networkidle').catch(() => {});
  await page.waitForTimeout(900);
  await shot(page, 'merchant-dashboard-data');
});

test('merchant goods dialog, dropdown and confirm', async ({ app, page }) => {
  const rows = [
    { id: 9, name: '测试棉质衬衫', category: '上衣', price: 12900, stock: 5, status: 1, itemType: 1, userId: 20, creater: 20, image: '' },
    { id: 10, name: '羊毛混纺大衣', category: '上衣', price: 89900, stock: 2, status: 2, itemType: 2, userId: 20, creater: 20, image: '' },
    { id: 11, name: '直筒牛仔裤', category: '下装', price: 32900, stock: 0, status: 3, itemType: 1, userId: 99, creater: 99, image: '' }
  ];
  await page.route('**/api/**', async route => {
    const req = route.request();
    const p = new URL(req.url()).pathname.replace(/^\/api\//, '');
    if (p === 'items/admin/page') return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ list: rows, total: 3, pages: 1 }) });
    if (p === 'categories') return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify([{ id: 1, name: '上衣' }, { id: 2, name: '下装' }]) });
    return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
  });
  await page.goto('/admin/index.html');
  await page.waitForLoadState('networkidle').catch(() => {});
  await page.evaluate(() => { document.querySelector('#app').__vue__.currentMenu = 'goods-list'; });
  await page.waitForTimeout(800);
  await shot(page, 'merchant-goods-rows');
  await page.getByRole('button', { name: /添加商品/ }).click();
  await page.waitForTimeout(500);
  await shot(page, 'merchant-goods-dialog');
  await page.locator('.el-dialog .el-select').first().click();
  await page.waitForTimeout(400);
  await shot(page, 'merchant-goods-select-open');
  await page.keyboard.press('Escape');
  await page.waitForTimeout(300);
  await page.evaluate(() => document.querySelector('.el-dialog__headerbtn').click());
  await page.waitForTimeout(700);
  await page.evaluate(() => {
    const btn = [...document.querySelectorAll('.el-table__body-wrapper button')]
      .find(el => el.textContent.includes('删除') && !el.disabled);
    if (btn) btn.click();
  });
  await page.waitForTimeout(500);
  await shot(page, 'merchant-delete-confirm');
  await page.keyboard.press('Escape');
  await page.waitForTimeout(300);
  await page.evaluate(() => document.querySelector('#app').__vue__.$message({ type: 'success', message: '保存成功' }));
  await page.waitForTimeout(300);
  await shot(page, 'merchant-success-message');
});

test('legacy admin users table and dialog', async ({ app, page }) => {
  await page.addInitScript(() => {
    sessionStorage.setItem('zmall-platform-token', 'visual-fixture');
    sessionStorage.setItem('zmall-platform-user', JSON.stringify({ id: 1, username: '平台管理员' }));
  });
  await page.route('**/api/**', async route => {
    const p = new URL(route.request().url()).pathname.replace(/^\/api\//, '');
    if (p === 'users/admin/page') return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ list: [
      { id: 20, username: '测试商家', phone: '13800138000', role: 2, status: 1, createTime: '2026-11-01 10:00:00' },
      { id: 21, username: '普通用户', phone: '13900139000', role: 1, status: 1, createTime: '2026-11-02 11:20:00' },
      { id: 22, username: '冻结商家', phone: '13700137000', role: 2, status: 0, createTime: '2026-11-03 09:10:00' }
    ], total: 3 }) });
    return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
  });
  await page.goto('/legacy-admin/users.html');
  await page.waitForLoadState('networkidle').catch(() => {});
  await page.waitForTimeout(600);
  await shot(page, 'legacy-users-rows');
  await page.getByRole('button', { name: /新增用户/ }).click();
  await page.waitForTimeout(400);
  await shot(page, 'legacy-users-dialog');
});

test('portal dialog and validation states', async ({ app, page }) => {
  await page.goto('/login.html');
  await page.waitForLoadState('networkidle').catch(() => {});
  await page.locator('input[type=password]').fill('');
  const submit = page.locator('button[type=submit], .loginform button').first();
  if (await submit.count()) await submit.click().catch(() => {});
  await page.waitForTimeout(500);
  await shot(page, 'portal-login-validation');
});

test('merchant element portals', async ({ app, page }) => {
  await page.route('**/api/**', async route => {
    const req = route.request();
    const p = new URL(req.url()).pathname.replace(/^\/api\//, '');
    if (req.method() !== 'GET') return route.continue();
    return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(p.endsWith('/page') ? { list: [], total: 0, pages: 0 } : {}) });
  }).catch(() => {});
  await page.goto('/admin/index.html');
  await page.waitForLoadState('networkidle').catch(() => {});
  await page.waitForTimeout(500);
  await page.locator('.el-dropdown-link').click();
  await page.waitForTimeout(400);
  await shot(page, 'merchant-user-dropdown');
  await page.keyboard.press('Escape');
  await page.waitForTimeout(300);
  await page.evaluate(() => { document.querySelector('#app').__vue__.currentMenu = 'coupon-list'; });
  await page.waitForTimeout(700);
  await page.getByRole('button', { name: /添加优惠券/ }).click();
  await page.waitForTimeout(500);
  await page.locator('.el-dialog .el-date-editor input').first().click();
  await page.waitForTimeout(500);
  await shot(page, 'merchant-date-picker');
});

test('portal coupon detail modal', async ({ app, page }) => {
  app.on('GET', '/coupons/available', ({ respond }) => respond({ list: [{
    id: 1, name: '秋日满减券', couponType: 1, type: 1, typeText: '满减券', discountValue: 2000,
    thresholdAmount: 10000, scopeTypeText: '全场通用', beginTime: '2026-11-01 00:00:00',
    endTime: '2026-12-01 23:59:59', perUserLimit: 2, totalNum: 100, receivedNum: 30,
    totalCount: 100, receivedCount: 30, purchasePrice: 0
  }], total: 1, pages: 1 }));
  await page.goto('/coupon-center.html');
  await page.waitForLoadState('networkidle').catch(() => {});
  await page.waitForTimeout(400);
  await page.locator('.flow-coupon-details').first().click();
  await page.waitForTimeout(400);
  await shot(page, 'portal-coupon-modal');
});

test('merchant comment ratings and status tags', async ({ app, page }) => {
  await page.route('**/api/**', async route => {
    const req = route.request();
    const p = new URL(req.url()).pathname.replace(/^\/api\//, '');
    if (p === 'comments/admin/page') return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ list: [
      { id: 1, itemName: '测试棉质衬衫', userId: 20, content: '面料舒服，版型合身，会回购。', rating: 5, images: '', reply: '感谢支持，期待再次光临。' },
      { id: 2, itemName: '羊毛混纺大衣', userId: 21, content: '颜色比图片深一些，整体满意。', rating: 3, images: '', reply: '' }
    ], total: 2 }) });
    return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
  });
  await page.goto('/admin/index.html');
  await page.waitForLoadState('networkidle').catch(() => {});
  await page.evaluate(() => { document.querySelector('#app').__vue__.currentMenu = 'comment-list'; });
  await page.waitForTimeout(800);
  await shot(page, 'merchant-comment-ratings');
});

test('platform governance audit dialog', async ({ app, page }) => {
  await page.addInitScript(() => {
    sessionStorage.setItem('zmall-platform-token', 'visual-fixture');
    sessionStorage.setItem('zmall-platform-user', JSON.stringify({ id: 1, username: '平台管理员' }));
  });
  await page.route('**/api/shop/**', async route => {
    const p = new URL(route.request().url()).pathname.replace(/^\/api\/shop\//, '');
    if (p === 'admin/applications') return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ list: [{ user_id: 20, shop_name: '测试店铺', contact: '张三', phone: '13800138000', address: '杭州市西湖区', description: '日常穿搭', state: 'PENDING', reason: '', version: 1 }], total: 1 }) });
    if (p === 'admin/shops') return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ list: [{ id: 1, user_id: 20, shop_name: '测试店铺', contact_phone: '13800138000', address: '杭州市西湖区', state: 'ACTIVE', version: 2 }], total: 1 }) });
    if (p === 'admin/shops/1/audit') return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ list: [{ action: 'APPROVE', operator: '管理员', createdAt: '2026-11-18 10:00:00' }] }) });
    return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
  });
  await page.goto('/legacy-admin/governance.html');
  await page.waitForLoadState('networkidle').catch(() => {});
  await page.waitForTimeout(700);
  await page.getByRole('button', { name: '审计记录' }).click();
  await page.waitForTimeout(500);
  await shot(page, 'legacy-governance-audit-dialog');
});
