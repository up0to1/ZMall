const { test, expect, item, deferred, noOverflow } = require('./fixtures.cjs');

function pendingOrder(status = 1) {
  return { id: '9001', status, statusText: status === 5 ? '已关闭' : status === 2 ? '待发货' : '待付款', totalFee: 15900, itemName: item.name, itemCount: 1, createTime: new Date(Date.now() - 60000).toISOString().slice(0, 19).replace('T', ' ') };
}

test('order lookup sends date and exact order ID and uses the embedded packages', async ({ app }) => {
  const parcel = {id: '101', status: 3, items: [{itemId: '9', name: item.name, num: 1}],
    logisticsNumber: 'SF-DEMO', events: [{action: 'ship', createdAt: '2026-12-12 12:00'}]};
  app.on('GET', '/orders/user/page', ({ respond }) => respond({
    list: [{...pendingOrder(3), packageAware: true, packages: [parcel]}], total: 1, pages: 1,
  }));
  app.on('GET', '/orders/9001/review-lines', ({ respond }) => respond([]));
  app.on('GET', '/items', ({ respond }) => respond([item]));
  app.on('POST', '/orders/9001/packages/101/disputes', ({ call, respond }) => {
    expect(call.body).toEqual({kind: 'delivery', description: '包裹长时间未更新', evidence: '运单 SF-DEMO'});
    parcel.disputes = [{kind: 'delivery', status: 'OPEN'}];
    return respond(null);
  });
  app.on('GET', '/orders/9001/packages', ({ respond }) => respond([parcel]));
  await app.page.goto('/order.html');
  await expect(app.page.getByText('SF-DEMO', {exact: true})).toBeVisible();
  await app.page.getByLabel('订单号', {exact: true}).fill('9001');
  await app.page.getByLabel('开始日期').fill('2026-12-01');
  await app.page.getByRole('button', {name: '查询', exact: true}).click();
  await expect.poll(() => app.requests.filter(r => r.path === '/orders/user/page').at(-1).url.searchParams.get('from'))
    .toBe('2026-12-01');
  expect(app.requests.filter(r => r.path === '/orders/user/page').at(-1).url.searchParams.get('orderId')).toBe('9001');
  expect(app.requests.some(r => r.path === '/orders/9001/packages')).toBe(false);
  await app.page.getByText('物流与售后时间线', {exact: true}).click();
  await expect(app.page.getByText('商家已发货 · 2026-12-12 12:00')).toBeVisible();
  await app.page.getByText('提交物流或售后申诉', {exact: true}).click();
  await app.page.getByLabel('问题说明').fill('包裹长时间未更新');
  await app.page.getByLabel('凭证说明').fill('运单 SF-DEMO');
  await app.page.getByRole('button', {name: '提交', exact: true}).click();
  await expect(app.page.getByText('物流申诉：处理中')).toBeVisible();
});

test('order products show images and detail links while deleted items stay as text', async ({ app }) => {
  const shirt = { itemId: '9', name: '纯棉白色短袖 T 恤 / 白色 M', image: '/fixture-shirt.svg', num: 1 };
  const deleted = { itemId: '11', name: '【旧款帽子】商品已删除', image: '/uploads/items/deleted.jpg', num: 1 };
  const missing = { itemId: '12', name: '旧款外套', image: '/fixture-shirt.svg', num: 1 };
  const first = { id: '101', status: 2, items: [shirt, deleted], paidAmount: 5900, refundedAmount: 0 };
  const second = { id: '102', status: 3, items: [{ itemId: '10', name: '宽松直筒牛仔裤 / 深蓝 L', num: 2 }], paidAmount: 10000, refundedAmount: 0, logisticsCompany: '顺丰', logisticsNumber: 'SF1234567890123456789012345' };
  app.on('GET', '/orders/user/page', ({ respond }) => respond({ list: [
    { ...pendingOrder(2), id: '2124423750555217922', itemName: shirt.name, itemCount: 4, packageAware: true, packages: [first, second] },
    { ...pendingOrder(5), id: '2123442174314225665' },
  ], total: 2, pages: 1 }));
  app.on('GET', '/orders/2123442174314225665', ({ respond }) => respond({ orderDetails: [shirt, missing] }));
  app.on('GET', '/items', ({ call, respond }) => {
    expect(new URL(call.url).searchParams.get('ids').split(',').sort()).toEqual(['10', '12', '9']);
    return respond([item, { id: '10', image: '/fixture-shirt.svg', status: 1 }]);
  });
  const path = '/orders/2124423750555217922/packages';
  app.on('GET', path, ({ respond }) => respond([first, second]));
  app.on('GET', '/orders/2124423750555217922/review-lines', ({ respond }) => respond([]));
  app.on('PUT', path + '/101/refund', ({ respond }) => {
    first.status = 5;
    first.refundedAmount = 5900;
    return respond(null);
  });
  await app.page.goto('/order.html');
  const packages = app.page.getByRole('region', { name: '店铺包裹' });
  await expect(packages.getByText('状态：待发货', { exact: true })).toBeVisible();
  await expect(packages.getByText(second.logisticsNumber, { exact: true })).toBeVisible();
  await expect(packages.getByRole('button', { name: '确认收货', exact: true })).toBeVisible();
  await expect(app.page.getByRole('link', { name: '回收站', exact: true })).toHaveAttribute('href', '/trash.html');
  const shirtLink = packages.getByRole('link', { name: shirt.name, exact: true });
  await expect(shirtLink).toHaveAttribute('href', '/item-detail.html?id=9');
  await expect(shirtLink.locator('img')).toHaveJSProperty('complete', true);
  await expect(packages.getByRole('link', { name: second.items[0].name }).locator('img')).toHaveAttribute('src', '/fixture-shirt.svg');
  for (const unavailable of [deleted, missing]) {
    const line = app.page.locator('.orders-line-product').filter({ hasText: unavailable.name });
    await expect(line).toContainText('商品已删除');
    await expect(line.locator('a, img')).toHaveCount(0);
  }
  await expect(app.page.locator('.orders-unpacked-items').getByRole('link', { name: shirt.name })).toHaveAttribute('href', '/item-detail.html?id=9');
  await noOverflow(app.page);
  await app.page.screenshot({ path: test.info().outputPath('orders.png'), fullPage: true });
  await packages.getByRole('button', { name: '申请退款', exact: true }).click();
  await expect(packages.getByText('状态：已退款', { exact: true })).toBeVisible();
  await expect(packages.locator('.order-package').first().locator('dd')).toHaveText(['¥59.00', '¥59.00', '暂无物流信息']);
  await shirtLink.click();
  await expect(app.page).toHaveURL(/\/item-detail\.html\?id=9$/);
});

test('ambiguous debit blocks resubmission until an explicit status query confirms payment', async ({ app }) => {
  let orderStatus = 1;
  app.on('GET', '/orders/9001', ({ respond }) => respond(pendingOrder(orderStatus)));
  app.on('POST', '/pay-orders/9002', ({ respond }) => respond({ msg: 'gateway timeout' }, 504));
  await app.page.goto('/pay.html?id=9001');
  await app.page.getByLabel('支付密码', { exact: true }).fill('fixture-password');
  await expect(app.page.getByRole('button', { name: '确认余额支付' })).toBeEnabled();
  const prepared = app.requests.filter(r => r.method === 'POST' && r.path === '/pay-orders').length;
  await app.page.getByRole('button', { name: '确认余额支付' }).click();
  const recheck = app.page.getByRole('button', { name: '重新查询支付状态' });
  await expect(recheck).toBeVisible();
  await expect(app.page.getByRole('button', { name: '确认余额支付' })).toBeDisabled();
  await expect(app.page.getByLabel('支付密码', { exact: true })).toBeDisabled();
  expect(app.requests.filter(r => r.method === 'POST' && r.path === '/pay-orders/9002')).toHaveLength(1);
  expect(app.requests.filter(r => r.method === 'POST' && r.path === '/pay-orders')).toHaveLength(prepared);
  await noOverflow(app.page);
  orderStatus = 2;
  await recheck.click();
  await expect(app.page.getByRole('heading', { name: '该订单已付款' })).toBeVisible();
  await expect(app.page.getByRole('button', { name: '确认余额支付' })).toHaveCount(0);
  expect(app.requests.filter(r => r.method === 'POST' && r.path === '/pay-orders/9002')).toHaveLength(1);
});

test('payment preparation conflict refreshes a cancelled order instead of allowing a stale charge', async ({ app }) => {
  let status = 1;
  app.on('GET', '/orders/9001', ({ respond }) => respond(pendingOrder(status)));
  app.on('POST', '/pay-orders', ({ respond }) => { status = 5; return respond({ msg: '订单已关闭' }, 409); });
  await app.page.goto('/pay.html?id=9001');
  await expect(app.page.getByRole('heading', { name: '订单无法支付' })).toBeVisible();
  await expect(app.page.getByRole('button', { name: '确认余额支付' })).toHaveCount(0);
  expect(app.requests.filter(r => r.path === '/pay-orders' && r.method === 'POST')).toHaveLength(1);
});

test('a definitive password rejection allows a corrected retry while preserving the order', async ({ app }) => {
  let attempts = 0;
  let status = 1;
  app.on('GET', '/orders/9001', ({ respond }) => respond(pendingOrder(status)));
  app.on('POST', '/pay-orders/9002', ({ respond }) => {
    if (++attempts === 1) return respond({ msg: '用户密码错误' }, 400);
    status = 2;
    return respond(null);
  });
  await app.page.goto('/pay.html?id=9001');
  await app.page.getByLabel('支付密码', { exact: true }).fill('wrong-password');
  await app.page.getByRole('button', { name: '确认余额支付' }).click();
  await expect(app.page.getByRole('alert').filter({ hasText: '用户密码错误' })).toBeVisible();
  await expect(app.page.getByRole('button', { name: '确认余额支付' })).toBeEnabled();
  await app.page.getByLabel('支付密码', { exact: true }).fill('corrected-password');
  await app.page.getByRole('button', { name: '确认余额支付' }).click();
  await expect(app.page).toHaveURL(/paysuccess.html\?orderId=9001/);
  expect(attempts).toBe(2);
});

test('an unresolved server payment blocks a freshly reloaded checkout as well', async ({ app }) => {
  app.on('GET', '/orders/9001', ({ respond }) => respond(pendingOrder()));
  app.on('POST', '/pay-orders', ({ respond }) => respond({ msg: '订单支付状态处理中或结果尚未确认，请查询订单状态，勿重复支付。' }, 409));
  await app.page.goto('/pay.html?id=9001');
  await expect(app.page.getByRole('button', { name: '重新查询支付状态' })).toBeVisible();
  await expect(app.page.getByRole('button', { name: '确认余额支付' })).toBeDisabled();
  await app.page.reload();
  await expect(app.page.getByRole('button', { name: '重新查询支付状态' })).toBeVisible();
  await expect(app.page.getByRole('button', { name: '确认余额支付' })).toBeDisabled();
  expect(app.requests.filter(r => r.path === '/pay-orders/9002')).toHaveLength(0);
});

test('cancellation locks payment and a conflict refreshes the authoritative order status', async ({ app }) => {
  let status = 1;
  const gate = deferred();
  app.page.on('dialog', dialog => dialog.accept());
  app.on('GET', '/orders/user/page', ({ respond }) => respond({ list: [pendingOrder(status)], total: 1, pages: 1 }));
  app.on('GET', '/orders/9001/review-lines', ({ respond }) => respond([]));
  app.on('PUT', '/orders/9001/cancel', async ({ respond }) => { await gate.promise; status = 2; return respond({ msg: '订单已付款' }, 409); });
  await app.page.goto('/order.html');
  await app.page.getByRole('button', { name: '取消订单', exact: true }).click();
  await expect(app.page.getByRole('button', { name: '去支付', exact: true })).toBeDisabled();
  gate.resolve();
  await expect(app.page.getByRole('button', { name: '申请退款', exact: true })).toBeVisible();
  await expect(app.page.getByRole('button', { name: '去支付', exact: true })).toHaveCount(0);
  expect(app.requests.filter(r => r.path === '/orders/9001/cancel')).toHaveLength(1);
  await noOverflow(app.page);
});

test('returning from another tab refreshes the order changed by that tab', async ({ app }) => {
  let status = 1;
  app.on('GET', '/orders/user/page', ({ respond }) => respond({ list: [pendingOrder(status)], total: 1, pages: 1 }));
  app.on('GET', '/orders/9001/review-lines', ({ respond }) => respond([]));
  app.on('GET', '/orders/9001', ({ respond }) => respond(pendingOrder(status)));
  app.on('POST', '/pay-orders/9002', ({ respond }) => { status = 2; return respond(null); });
  await app.page.goto('/order.html');
  await expect(app.page.getByRole('button', { name: '去支付', exact: true })).toBeVisible();
  const second = await app.context.newPage();
  await second.goto('/pay.html?id=9001');
  await second.getByLabel('支付密码', { exact: true }).fill('fixture-password');
  await second.getByRole('button', { name: '确认余额支付' }).click();
  await expect(second).toHaveURL(/paysuccess.html\?orderId=9001/);
  await app.page.bringToFront();
  // A pageshow event also covers browsers that keep headless tabs "visible".
  await app.page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true })));
  await expect(app.page.getByRole('button', { name: '申请退款', exact: true })).toBeVisible();
  await expect(app.page.getByRole('button', { name: '去支付', exact: true })).toHaveCount(0);
  await second.close();
});


test('received SKU line opens its own review dialog while a pending line has no review action', async ({ app }) => {
  const first = { id: '101', itemId: '9', skuId: '109', name: '衬衫 / 白色 M', num: 1, image: '/fixture-shirt.svg' };
  const second = { id: '102', itemId: '9', skuId: '111', name: '衬衫 / 蓝色 M', num: 1, image: '/fixture-shirt.svg' };
  const parcels = [{ id: '401', status: 4, paidAmount: 15900, refundedAmount: 0, items: [first] },
    { id: '402', status: 2, paidAmount: 17900, refundedAmount: 0, items: [second] }];
  let reviewed = false;
  app.page.on('dialog', dialog => dialog.accept());
  app.on('GET', '/orders/user/page', ({ respond }) => respond({ list: [{ ...pendingOrder(3), packageAware: true, packages: parcels }], total: 1, pages: 1 }));
  app.on('GET', '/orders/9001/packages', ({ respond }) => respond(parcels));
  app.on('GET', '/orders/9001/review-lines', ({ respond }) => respond([{ ...first, state: reviewed ? 'REVIEWED' : 'AVAILABLE' }, { ...second, state: 'UNAVAILABLE' }]));
  app.on('GET', '/items', ({ respond }) => respond([item]));
  app.on('POST', '/comments', ({ call, respond }) => {
    expect(call.body.orderDetailId).toBe('101');
    expect(call.body.skuId).toBe('109');
    expect(call.body.content).toBe('尺码合适');
    reviewed = true; return respond(null);
  });
  await app.page.goto('/order.html');
  const buttons = app.page.getByRole('button', { name: '评价商品', exact: true });
  await expect(buttons).toHaveCount(1);
  await buttons.click();
  const dialog = app.page.getByRole('dialog');
  await expect(dialog).toContainText(first.name);
  const thumbnail = dialog.locator('img');
  await expect(thumbnail).toHaveCount(1);
  await expect(thumbnail).toHaveAttribute('src', first.image);
  await expect(thumbnail).toHaveJSProperty('complete', true);
  await noOverflow(app.page);
  await dialog.getByLabel('评价内容').fill('尺码合适');
  await dialog.getByRole('button', { name: '提交评价' }).click();
  await expect(dialog).toHaveCount(0);
  await expect(app.page.locator('.order-package').first()).toContainText('已评价');
  await expect(buttons).toHaveCount(0);
  expect(app.requests.filter(r => r.path.endsWith('/comment') && r.method === 'PUT')).toHaveLength(0);
});
