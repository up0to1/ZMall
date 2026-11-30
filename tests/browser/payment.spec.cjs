const { test, expect, item, deferred, noOverflow } = require('./fixtures.cjs');

function pendingOrder(status = 1) {
  return { id: '9001', status, statusText: status === 5 ? '已关闭' : status === 2 ? '待发货' : '待付款', totalFee: 15900, itemName: item.name, itemCount: 1, createTime: new Date(Date.now() - 60000).toISOString().slice(0, 19).replace('T', ' ') };
}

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
