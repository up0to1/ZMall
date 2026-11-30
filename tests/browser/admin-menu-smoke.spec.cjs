const { test, expect, noOverflow } = require('./fixtures.cjs');

const views = [
  ['dashboard', '运营概览'],
  ['goods-list', '商品列表'],
  ['goods-stock', '库存管理'],
  ['goods-replenishment', '补货与采购'],
  ['goods-category', '商品分类'],
  ['order-list', '订单列表'],
  ['coupon-list', '优惠券列表'],
  ['seckill-item', '秒杀商品'],
  ['seckill-coupon', '秒杀优惠券'],
  ['comment-list', '评价列表'],
  ['fans-list', '粉丝列表'],
  ['fans-feed', '推送管理'],
  ['ai-model-system-images', '模特图池'],
  ['ai-model-generate', '生成模特图'],
  ['ai-model-tasks', '任务列表'],
  ['profit-stats', '利润统计'],
  ['ai-stats', 'AI 数据看板'],
  ['shop-profile', '商家信息'],
  ['change-password', '修改密码'],
];

function emptyReadResult(path) {
  if (path === 'items/admin/stats/category-distribution') return [];
  if (path.endsWith('/page')) return { list: [], total: 0, pages: 0 };
  if (path === 'items/admin/replenishment/overview') {
    return { items: [], sales_quality: 'incomplete', default_policy: null };
  }
  if (path.startsWith('items/admin/replenishment/')) return { items: [] };
  if (path === 'merchant/dashboard/today') {
    return { todayOrders: 0, todaySales: 0, todayNewFans: 0, totalItems: 0 };
  }
  if (path.endsWith('/stats') || path.endsWith('/overview') || path === 'merchant/profile') return {};
  if (path.includes('/list') || path.includes('/trend') || path.includes('/top-items')
      || path.endsWith('/low') || path.endsWith('/addresses') || path.endsWith('/rating-dist')) return [];
  return {};
}

test('all 19 merchant workbench views render without script errors or horizontal overflow', async ({ app }) => {
  const requests = [];
  let inFlight = 0;
  await app.page.route('**/api/**', async route => {
    const request = route.request();
    const path = new URL(request.url()).pathname.replace(/^\/api\//, '');
    requests.push(`${request.method()} ${path}`);
    inFlight += 1;
    try {
      expect(request.method(), `menu navigation must remain read-only: ${path}`).toBe('GET');
      return await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(emptyReadResult(path)) });
    } finally {
      inFlight -= 1;
    }
  });

  await app.page.goto('/admin/index.html');
  await expect(app.page.locator('#zma-main')).toBeVisible();

  for (const [key, label] of views) {
    const navigation = app.page.locator('#zma-navigation');
    if (!(await navigation.isVisible())) await app.page.locator('#zma-nav-toggle').click();
    const menuItem = navigation.locator('.el-menu-item').filter({ hasText: label }).first();
    await menuItem.click();
    await expect(menuItem).toHaveClass(/\bis-active\b/);
    await expect(app.page.locator('#zma-main h1, #zma-main h2, #zma-main h3').first()).toBeVisible();
    await expect.poll(() => inFlight).toBe(0);
    await noOverflow(app.page);
  }

  expect(requests.length).toBeGreaterThan(0);
  expect(requests.every(request => request.startsWith('GET '))).toBe(true);
});
