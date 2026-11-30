const { test, expect, item, deferred, noOverflow } = require('./fixtures.cjs');

async function goodsPage(app, expectHeading = true) {
  await app.page.goto('/admin/index.html');
  const drawer = app.page.getByRole('button', { name: /打开.*导航|展开.*导航|打开.*菜单/ });
  if (await drawer.isVisible()) await drawer.click();
  await app.page.getByRole('menuitem', { name: '商品列表', exact: true }).click();
  if (expectHeading) await expect(app.page.getByRole('heading', { name: '商品列表', exact: true })).toBeVisible();
}

test('merchant 403 keeps authentication and retry recovers the goods list', async ({ app }) => {
  let forbidden = true;
  app.on('GET', '/items/admin/page', ({ respond }) => forbidden ? respond({ msg: '无权限' }, 403) : respond({ list: [{ ...item, creater: 20 }], total: 1 }));
  await app.page.clock.install();
  await goodsPage(app);
  await expect(app.page.getByText('当前账号无权限访问商品列表', { exact: true })).toBeVisible();
  // Assert retained auth after the old 1500ms auto-logout callback would have fired.
  await app.page.clock.fastForward(2000);
  expect(await app.page.evaluate(() => localStorage.getItem('zm-admin-token'))).toBe('isolated-admin-fixture');
  await expect(app.page).toHaveURL(/admin\/index.html/);
  forbidden = false;
  await app.page.getByRole('button', { name: '重试加载', exact: true }).click();
  await expect(app.page.getByRole('cell', { name: item.name, exact: true }).first()).toBeVisible();
  await noOverflow(app.page);
});

test('merchant 401 clears authentication and returns to login', async ({ app }) => {
  app.page.on('dialog', dialog => dialog.accept());
  app.on('GET', '/items/admin/page', ({ respond }) => respond({ msg: 'expired' }, 401));
  await goodsPage(app, false);
  await expect(app.page).toHaveURL(/\/login.html/);
  expect(await app.page.evaluate(() => localStorage.getItem('zm-admin-token'))).toBeNull();
});

test('fans and comments render serialized counts while rejecting invalid statistics', async ({ app }) => {
  let rating = 4.5;
  let recentPaidFans = '1';
  app.on('GET', '/shop/fans/stats', ({ respond }) => respond({
    totalFans: '2', todayNew: '0', weekNew: '1', activeFans: '2', recentPaidFans,
  }));
  app.on('GET', '/shop/fans/page', ({ respond }) => respond({ total: '0', list: [] }));
  app.on('GET', '/comments/admin/stats', ({ respond }) => respond({
    totalComments: '3', todayNew: '2', avgRating: rating, pendingReply: '1',
  }));
  app.on('GET', '/comments/admin/page', ({ respond }) => respond({ total: '0', list: [] }));

  await app.page.goto('/admin/index.html');
  const navigation = app.page.locator('#zma-navigation');
  const open = async (name) => {
    const toggle = app.page.locator('#zma-nav-toggle');
    if (await toggle.isVisible()) {
      await expect(toggle).toHaveAttribute('aria-expanded', 'false');
      await toggle.click();
    }
    await navigation.getByRole('menuitem', { name, exact: true }).click();
  };
  const cards = app.page.locator('.zma-summary .page-card');
  await open('粉丝列表');
  await expect(cards).toHaveText([/2\s*粉丝总数/, /0\s*今日新增/, /1\s*本周新增/, /1\s*活跃粉丝/]);
  await open('评价列表');
  await expect(cards).toHaveText([/3\s*评价总数/, /2\s*今日新增/, /4\.5\s*平均评分/, /1\s*待回复/]);
  rating = 'unknown';
  recentPaidFans = null;
  await open('粉丝列表');
  await expect(cards).toHaveText([/2\s*粉丝总数/, /0\s*今日新增/, /1\s*本周新增/, /暂不可用\s*活跃粉丝/]);
  await open('评价列表');
  await expect(app.page.getByText(/评价统计：响应未提供完整数据/)).toBeVisible();
  await expect(cards).toHaveCount(0);
});

for (const [title, url, filter, row] of [
  ['评价列表', '/comments/admin/page', 'content', value => ({ id: '91', content: value, rating: 4 })],
  ['粉丝列表', '/shop/fans/page', 'keyword', value => ({ userId: value })],
  ['推送管理', '/shop/feed/page', 'keyword', value => ({ id: '91', content: value })],
]) {
  test(`social lists paginate and search the full server dataset on ${title}`, async ({ app }) => {
    app.on('GET', '/comments/admin/stats', ({ respond }) => respond({
      totalComments: '1011', todayNew: '0', avgRating: 4, pendingReply: '0',
    }));
    app.on('GET', '/shop/fans/stats', ({ respond }) => respond({
      totalFans: '1011', todayNew: '0', weekNew: '0', recentPaidFans: '0',
    }));
    let pageTwoUnavailable = true;
    app.on('GET', url, ({ req, respond }) => {
      const params = new URL(req.url()).searchParams;
      const value = params.get(filter);
      const page = params.get('page');
      if (params.get('size') !== '10') return respond({ total: '1011', list: [row('1000001')] });
      if (value === '8300001') return respond({ total: '1', list: [row(value)] });
      if (page === '2' && pageTwoUnavailable) return respond({ msg: '暂不可用' }, 503);
      return respond({ total: '1011', list: [row(page === '2' ? '2000001' : '1000001')] });
    });
    await app.page.goto('/admin/index.html');
    const toggle = app.page.locator('#zma-nav-toggle');
    if (await toggle.isVisible()) await toggle.click();
    await app.page.locator('#zma-navigation').getByRole('menuitem', { name: title, exact: true }).click();
    const table = app.page.locator('.el-table__body-wrapper');
    await expect(app.page.getByText(/共 1011 条/)).toBeVisible();
    await expect(table.getByText('1000001', { exact: true })).toBeVisible();
    await app.page.locator('.el-pagination .btn-next').click();
    await expect(app.page.getByText('重试加载', { exact: true })).toBeVisible();
    await expect(table.getByText('1000001', { exact: true })).toHaveCount(0);
    pageTwoUnavailable = false;
    await app.page.getByRole('button', { name: '重试加载', exact: true }).click();
    await expect(table.getByText('2000001', { exact: true })).toBeVisible();
    await app.page.locator('.search-bar input').fill('8300001');
    await app.page.locator('.search-bar .el-button--primary').click();
    await expect(table.getByText('8300001', { exact: true })).toBeVisible();
    await expect(app.page.getByText(/共 1 条/)).toBeVisible();
    await app.page.getByRole('button', { name: '重置', exact: true }).click();
    await expect(table.getByText('1000001', { exact: true })).toBeVisible();
  });
}

for (const [title, url, filter] of [
  ['订单列表', '/orders/merchant/page', 'orderId'],
  ['优惠券列表', '/coupons/admin/page', 'status'],
]) {
  test(`transaction lists use server paging and retain the applied filters on ${title}`, async ({ app }) => {
    app.on('GET', '/coupons/admin/stats', ({ respond }) => respond({
      totalIssued: 0, totalReceived: 0, totalUsed: 0, receiveRate: 0, useRate: 0,
    }));
    app.on('GET', '/items/admin/page', ({ respond }) => respond({ list: [], total: 0 }));
    app.on('GET', '/orders/merchant/sales-trend', ({ respond }) => respond([]));
    app.on('GET', '/orders/merchant/top-items', ({ respond }) => respond([]));
    app.on('GET', url, ({ call, respond }) => {
      const params = call.url.searchParams;
      const filtered = params.get(filter) === (filter === 'status' ? '0' : '8300001');
      const id = filtered ? '8300001' : params.get('page') === '2' ? '2000001' : '1000001';
      return respond({
        total: filtered ? '1' : '1011',
        list: [{ id, name: id, status: filter === 'status' && filtered ? 2 : 1, couponType: 1, type: 1, totalFee: 100 }],
      });
    });
    await app.page.goto('/admin/index.html');
    const toggle = app.page.locator('#zma-nav-toggle');
    if (await toggle.isVisible()) await toggle.click();
    await app.page.locator('#zma-navigation').getByRole('menuitem', { name: title, exact: true }).click();
    const table = app.page.locator('.el-table__body-wrapper');
    await expect(app.page.getByText(/共 1011 条/)).toBeVisible();
    await app.page.locator('.el-pagination .btn-next').click();
    await expect(table.getByText('2000001', { exact: true }).first()).toBeVisible();
    if (filter === 'status') {
      await app.page.getByPlaceholder('状态', { exact: true }).click();
      await app.page.locator('.el-select-dropdown').getByText('已下架', { exact: true }).click();
    } else {
      await app.page.getByPlaceholder('订单号').fill('8300001');
    }
    await app.page.locator('.search-bar .el-button--primary').click();
    await expect(table.getByText('8300001', { exact: true }).first()).toBeVisible();
    await expect(app.page.getByText(/共 1 条/)).toBeVisible();
    await app.page.getByRole('button', { name: '重置', exact: true }).click();
    await expect(table.getByText('1000001', { exact: true }).first()).toBeVisible();
  });
}

for (const publishRetrySafe of [true, false]) {
test(`batch push resumes or pauses safely when server retry support is ${publishRetrySafe}`, async ({ app }) => {
  const submitted = [];
  app.on('GET', '/shop/feed/page', ({ respond }) => respond({ total: '0', list: [], publishRetrySafe }));
  app.on('GET', '/items/admin/page', ({ respond }) => respond({
    total: '3', pages: '1', list: [1, 2, 3].map(id => ({ id: String(id), name: '本店商品' + id, price: 100 })),
  }));
  let interrupt = true;
  app.on('POST', '/shop/feed', ({ call, respond }) => {
    submitted.push([call.body.itemId, call.headers['idempotency-key']]);
    if (call.body.itemId === '2' && interrupt) return respond({ msg: '临时失败' }, 503);
    return respond('9001');
  });
  await app.page.goto('/admin/index.html');
  const toggle = app.page.locator('#zma-nav-toggle');
  if (await toggle.isVisible()) await toggle.click();
  await app.page.locator('#zma-navigation').getByRole('menuitem', { name: '推送管理', exact: true }).click();
  await app.page.locator('#zma-main button').filter({ hasText: '发布推送' }).click();
  const dialog = app.page.getByRole('dialog', { name: '发布推送' });
  await dialog.getByPlaceholder('请输入推送内容，如新品上架、促销活动等').fill('批量推送');
  const itemsLoaded = app.page.waitForResponse(res => new URL(res.url()).pathname === '/api/items/admin/page');
  await dialog.getByText('全部商品', { exact: true }).click();
  await itemsLoaded;
  await dialog.getByRole('button', { name: /^发\s*布$/ }).click();
  await expect(dialog.getByText(/已确认 1\/3 条/)).toBeVisible();
  expect(submitted.map(row => row[0])).toEqual(['1', '2']);
  if (!publishRetrySafe) {
    await expect(dialog.getByRole('button', { name: '继续发布' })).toBeDisabled();
    await expect(dialog.getByText(/推送结果待核对/)).toBeVisible();
    return;
  }
  interrupt = false;
  await dialog.getByRole('button', { name: '继续发布' }).click();
  await expect(dialog).toBeHidden();
  expect(submitted.map(row => row[0])).toEqual(['1', '2', '2', '3']);
  expect(submitted[1][1]).toBeTruthy();
  expect(submitted[2][1]).toBe(submitted[1][1]);
});
}

test('profit statistics accepts serialized cent amounts without treating invalid values as zero', async ({ app }) => {
  let netProfit = 'unknown';
  app.on('GET', '/orders/merchant/profit-stats', ({ respond }) => respond({
    orderCount: 1, totalSales: '50', totalCost: '20', totalShippingFee: '1',
    totalDiscount: '0', grossProfit: '30', netProfit, profitMargin: 58,
  }));
  app.on('GET', '/orders/merchant/profit-trend', ({ respond }) => respond([
    { date: '2026-11-10', sales: '50', cost: '20', shippingFee: '1', netProfit: '29' },
  ]));

  await app.page.goto('/admin/index.html');
  const navigation = app.page.locator('#zma-navigation');
  if (!(await navigation.isVisible())) await app.page.locator('#zma-nav-toggle').click();
  await navigation.getByRole('menuitem', { name: '利润统计' }).click();
  await expect(app.page.getByText(/利润概览：响应未提供完整数据/)).toBeVisible();
  await expect(app.page.locator('.stat-value')).toHaveCount(0);

  netProfit = '29';
  await app.page.getByRole('button', { name: '重试加载', exact: true }).click();
  await expect(app.page.locator('.stat-card').filter({ hasText: '净利润' })).toContainText('0.29');
  await expect(app.page.getByText(/利润趋势：响应未提供完整数据/)).toHaveCount(0);
});

test('dashboard shows serialized sales and order counts while rejecting incomplete trends', async ({ app }) => {
  let sales = null;
  app.on('GET', '/merchant/dashboard/today', ({ respond }) => respond({
    todayOrders: '4', todaySales: '198', todayNewFans: '0', totalItems: '0',
  }));
  app.on('GET', '/orders/merchant/stats', ({ respond }) => respond({
    todayNew: '4', pendingShip: '1', shipped: '0', refunding: '0', todaySales: '198',
  }));
  app.on('GET', '/merchant/dashboard/sales', ({ respond }) => respond([
    { date: '2026-11-10', sales, orders: '3' },
  ]));

  await app.page.goto('/admin/index.html');
  await expect(app.page.getByText(/销售趋势：响应未提供完整数据/)).toBeVisible();
  await expect(app.page.locator('.stat-value')).toHaveCount(0);

  sales = '198';
  await app.page.getByRole('button', { name: '刷新数据' }).click();
  await expect(app.page.locator('.stat-card').filter({ hasText: '今日销售额' })).toContainText('1.98');
  await expect(app.page.getByText(/销售趋势：响应未提供完整数据/)).toHaveCount(0);
});

test('dashboard distinguishes a failed seckill request from a store with no activities', async ({ app }) => {
  let state = 'unavailable';
  app.on('GET', '/merchant/dashboard/seckill', ({ respond }) => {
    if (state === 'unavailable') return respond({ msg: '服务暂不可用' }, 503);
    if (state === 'malformed') return respond({});
    return respond([]);
  });
  await app.page.goto('/admin/index.html');
  await expect(app.page.getByText(/秒杀活动：加载失败/)).toBeVisible();
  await expect(app.page.getByText('暂无秒杀活动', { exact: true })).toHaveCount(0);

  state = 'malformed';
  await app.page.getByRole('button', { name: '刷新数据' }).click();
  await expect(app.page.getByText(/秒杀活动：响应未提供完整数据/)).toBeVisible();
  await expect(app.page.getByText('暂无秒杀活动', { exact: true })).toHaveCount(0);

  state = 'empty';
  await app.page.getByRole('button', { name: '刷新数据' }).click();
  await expect(app.page.getByText('暂无秒杀活动', { exact: true })).toBeVisible();
});

test('dashboard category distribution distinguishes failure, empty catalog, and counted categories', async ({ app }) => {
  let payload = null;
  app.on('GET', '/items/admin/stats/category-distribution', ({ respond }) =>
    payload === null ? respond({ msg: '暂不可用' }, 503) : respond(payload));
  await app.page.goto('/admin/index.html');
  await expect(app.page.getByText(/商品类别分布：加载失败/)).toBeVisible();
  await expect(app.page.getByText('暂无在售或已下架商品。')).toHaveCount(0);

  payload = [];
  await app.page.getByRole('button', { name: '刷新数据' }).click();
  await expect(app.page.getByText('暂无在售或已下架商品。')).toBeVisible();

  payload = [{ name: '服装 / 上衣', itemCount: '2' }, { name: '未分类', itemCount: '1' }];
  await app.page.getByRole('button', { name: '刷新数据' }).click();
  await expect.poll(() => app.page.evaluate(() => {
    const chart = window.echarts?.getInstanceByDom(document.getElementById('categoryChart'));
    return chart?.getOption().series[0].data;
  })).toEqual([{ name: '服装 / 上衣', value: 2 }, { name: '未分类', value: 1 }]);
});

test('dashboard order chart renders disjoint states and omits overlapping headline counters', async ({ app }) => {
  app.on('GET', '/orders/merchant/stats', ({ respond }) => respond({
    todayNew: '4', pendingShip: '20', shipped: '7', refunding: '3', todaySales: '198',
    statusDistribution: { 1: '2', 2: '1', 5: '1' },
  }));
  await app.page.goto('/admin/index.html');
  await expect.poll(() => app.page.evaluate(() => {
    const chart = window.echarts?.getInstanceByDom(document.getElementById('orderStatusChart'));
    return chart?.getOption().series[0].data;
  })).toEqual([
    { name: '待付款', value: 2 }, { name: '待发货', value: 1 }, { name: '已关闭', value: 1 },
  ]);
});

test('AI dashboard renders serialized task counts and rating data', async ({ app }) => {
  let trendUnavailable = false;
  app.on('GET', '/merchant/dashboard/ai-overview', ({ respond }) => respond({
    taskTotal: '2', taskToday: '2', successCount: '1', failedCount: '1', processingCount: '0',
    pendingCount: '0', successRate: 0.5, avgCostMs: '1200', publishedCount: '0', publishRate: 0,
    avgRating: 5, ratingCount: '1', rejectCount: '0', rejectRate: 0, poolCount: '0',
  }));
  app.on('GET', '/merchant/dashboard/ai-trend', ({ respond }) => trendUnavailable ? respond({ msg: '暂不可用' }, 503) : respond([
    { date: '2026-11-10', total: '2', success: '1', failed: '1', avgCostMs: '1200' },
  ]));
  app.on('GET', '/merchant/dashboard/ai-rating-dist', ({ respond }) => respond([{ star: 5, count: '1' }]));
  await app.page.goto('/admin/index.html');
  const navigation = app.page.locator('#zma-navigation');
  if (!(await navigation.isVisible())) await app.page.locator('#zma-nav-toggle').click();
  await navigation.getByRole('menuitem', { name: 'AI 数据看板' }).click();
  await expect(app.page.locator('.stat-card').filter({ hasText: '累计任务' })).toContainText('2');
  await expect.poll(() => app.page.evaluate(() => {
    const chart = id => window.echarts?.getInstanceByDom(document.getElementById(id))?.getOption();
    return [chart('aiTrendChart')?.series[3].data[0], chart('aiRatingBar')?.series[0].data[0].value];
  })).toEqual([1200, 1]);

  trendUnavailable = true;
  await app.page.getByText('近30天', { exact: true }).click();
  await expect(app.page.getByText(/AI趋势：加载失败/)).toBeVisible();
  await expect(app.page.locator('#aiTrendChart canvas')).toHaveCount(0);
});

test('a failed goods save retains the form and can be retried after permission is restored', async ({ app }) => {
  let fail = true;
  const gate = deferred();
  app.on('GET', '/items/admin/page', ({ respond }) => respond({ list: [], total: 0 }));
  app.on('POST', '/items/admin', async ({ respond }) => { await gate.promise; return fail ? respond({ msg: '无权修改' }, 403) : respond(501); });
  await goodsPage(app);
  await app.page.getByRole('button', { name: /添加商品/ }).click();
  const dialog = app.page.getByRole('dialog', { name: '添加商品', exact: true });
  await dialog.getByPlaceholder('请输入商品名称').fill('保留草稿的测试上衣');
  await dialog.getByPlaceholder('请选择分类').click();
  await app.page.getByRole('listitem').filter({ hasText: /^上衣$/ }).click();
  await dialog.getByPlaceholder('请输入品牌').fill('测试品牌');
  const save = dialog.getByRole('button', { name: /确\s*定/ });
  await save.click();
  await expect(save).toHaveClass(/is-loading/);
  gate.resolve();
  await expect(app.page.getByText(/无权限保存此商品|无权修改/).first()).toBeVisible();
  await expect(dialog).toBeVisible();
  await expect(dialog.getByPlaceholder('请输入商品名称')).toHaveValue('保留草稿的测试上衣');
  await expect(save).not.toHaveClass(/is-loading/);
  await noOverflow(app.page);
  fail = false;
  await save.click();
  await expect(dialog).not.toBeVisible();
  expect(app.requests.filter(r => r.path === '/items/admin' && r.method === 'POST')).toHaveLength(2);
});

test('partial seckill save stays open and reports the completed product change before retry', async ({ app }) => {
  let fail = true;
  app.on('GET', '/items/admin/page', ({ respond }) => respond({ list: [{ ...item, creater: 20, itemType: 1 }], total: 1 }));
  app.on('PUT', '/items/admin/itemType/9/2', ({ respond }) => respond(null));
  app.on('POST', '/seckill/admin/item', ({ respond }) => fail ? respond({ msg: '关联服务失败' }, 503) : respond(null));
  await goodsPage(app);
  await app.page.getByRole('button', { name: '设为秒杀', exact: true }).first().click();
  const dialog = app.page.getByRole('dialog', { name: '设为秒杀商品', exact: true });
  const format = offset => {
    const d = new Date(Date.now() + offset);
    const pad = n => String(n).padStart(2, '0');
    return `${d.getFullYear()}-${pad(d.getMonth()+1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
  };
  await dialog.getByPlaceholder('开抢时间').fill(format(3600000));
  await dialog.getByPlaceholder('开抢时间').press('Tab');
  await dialog.getByPlaceholder('结束时间').fill(format(7200000));
  await dialog.getByPlaceholder('结束时间').press('Tab');
  const save = dialog.getByRole('button', { name: /确\s*定/ });
  await save.click();
  await expect(app.page.getByText('商品类型已更新，但秒杀信息保存失败，请重试', { exact: true })).toBeVisible();
  await expect(dialog).toBeVisible();
  await expect(save).not.toHaveClass(/is-loading/);
  await expect(dialog.getByPlaceholder('开抢时间')).not.toHaveValue('');
  fail = false;
  await save.click();
  await expect(dialog).not.toBeVisible();
  expect(app.requests.filter(r => r.path === '/seckill/admin/item' && r.method === 'POST')).toHaveLength(2);
  expect(app.requests.filter(r => r.path === '/items/admin' && r.method === 'POST')).toHaveLength(0);
});
