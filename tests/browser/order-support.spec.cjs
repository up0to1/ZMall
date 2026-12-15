const { test, expect } = require('./fixtures.cjs');

test('payment review retains an unverified case until the platform explicitly closes it', async ({ app }) => {
  await app.context.addInitScript(() => sessionStorage.setItem('zmall-platform-token', 'isolated-platform'));
  const base = '/orders/admin/return-payment-reviews';
  const row = {case_id: '9007199254740999', order_id: '9007199254740993', package_id: '9007199254740995',
    merchant_id: '7', reason: '尺寸不合适', version: 1, created_at: '2026-12-12T10:00:00'};
  let closed = false;
  app.on('GET', '/orders/admin/support', ({ respond }) => respond({disputes: [], events: []}));
  app.on('GET', base, ({ call, respond }) => {
    expect(call.headers.authorization).toBe('Bearer isolated-platform');
    const resolved = call.url.searchParams.get('resolved') === 'true';
    return respond({reviews: resolved === closed ? [row] : [], has_more: false});
  });
  app.on('POST', base + '/' + row.case_id + '/resolve', ({ call, respond }) => {
    expect(call.body).toEqual({approved: true, version: 1, decision: expect.any(String), note: '缺少原始支付记录'});
    if (call.body.decision === 'RESUME') return respond({reason_code:'RETURN_PAYMENT_UNVERIFIED'}, 409);
    expect(call.body.decision).toBe('CLOSE');
    closed = true;
    Object.assign(row, {decision:'CLOSE', actor_id:'70', note:call.body.note, resolved_at:'2026-12-12T11:00:00'});
    return respond({recorded:true});
  });
  await app.page.goto('/legacy-admin/order-support.html');
  const panel = app.page.getByRole('region', {name:'回寄退货支付核实'});
  await panel.getByRole('button', {name:'查看支付核实'}).click();
  await panel.getByLabel('处理方式').selectOption('RESUME');
  await panel.getByLabel('处理说明').fill('缺少原始支付记录');
  await panel.getByRole('button', {name:'确认核实并转交'}).click();
  await expect(panel.getByText(/支付或商品分摊凭证仍不足/)).toBeVisible();
  await panel.getByLabel('处理方式').selectOption('CLOSE');
  await panel.getByRole('button', {name:'确认结案'}).click();
  await expect(panel.getByText('已结案，未退款。')).toBeVisible();
  await panel.getByRole('button', {name:'处理记录'}).click();
  await expect(panel.getByText('缺少原始支付记录', {exact:true})).toBeVisible();
  expect(app.requests.filter(call => call.method === 'POST')).toHaveLength(2);
});

test('platform resolves a dispute and reloads its audit event', async ({ app }) => {
  await app.context.addInitScript(() => sessionStorage.setItem('zmall-platform-token', 'isolated-platform'));
  const path = '/orders/admin/support';
  const dispute = {id: '21', orderId: '2124423750555217922', kind: 'delivery', status: 'OPEN',
    description: '物流长时间无更新', evidence: '运单 SF-DEMO'};
  app.on('GET', path, ({ call, respond }) => {
    expect(call.headers.authorization).toBe('Bearer isolated-platform');
    return respond({disputes: [dispute], events: dispute.resolution
      ? [{orderId: dispute.orderId, packageId: 101, actorType: 'PLATFORM', action: 'dispute-close'}] : []});
  });
  app.on('PUT', path + '/21', ({ call, respond }) => {
    dispute.status = 'CLOSED';
    dispute.resolution = call.body.resolution;
    return respond(null);
  });
  await app.page.goto('/legacy-admin/order-support.html');
  await expect(app.page.getByText('物流长时间无更新')).toBeVisible();
  await app.page.getByLabel('处理意见').fill('已联系商家核对物流');
  await app.page.getByRole('button', {name: '记录并结案'}).click();
  await expect(app.page.getByText('已联系商家核对物流')).toBeVisible();
  await expect(app.page.getByRole('cell', {name: '处理申诉'})).toBeVisible();
});

test('platform closes a missing-proof inventory case without a refund or restock action', async ({ app }) => {
  await app.context.addInitScript(() => sessionStorage.setItem('zmall-platform-token', 'isolated-platform'));
  const base = '/orders/admin/return-inventory-reviews';
  const row = {receipt_id: '9007199254740999', order_id: '9007199254740993', package_id: '9007199254740995',
    merchant_id: '7', reason_code: 'MISSING_ORIGINAL_SKU_DEDUCTION', explanation: '找不到原始 SKU 扣减凭证',
    explained_at: '2026-12-12T10:00:00'};
  let resolution = null;
  app.on('GET', '/orders/admin/support', ({ respond }) => respond({disputes: [], events: []}));
  app.on('GET', base, ({ call, respond }) => {
    expect(call.headers.authorization).toBe('Bearer isolated-platform');
    const closed = call.url.searchParams.get('closed') === 'true';
    return respond({reviews: closed ? (resolution ? [{...row, ...resolution}] : []) : (resolution ? [] : [row]), has_more: false});
  });
  app.on('POST', base + '/' + row.receipt_id + '/close', ({ call, respond }) => {
    expect(call.body).toEqual({approved: true, note: '核实凭证缺失'});
    resolution = {closure_note: call.body.note, closed_by: '70', closed_at: '2026-12-12T11:00:00'};
    return respond({recorded: true});
  });
  await app.page.goto('/legacy-admin/order-support.html');
  const panel = app.page.getByRole('region', {name: '退货库存核对'});
  await panel.getByRole('button', {name: '查看库存核对'}).click();
  await expect(panel.getByText(row.explanation)).toBeVisible();
  await expect(panel.getByText('不会再次退款，也不会变更库存。')).toBeVisible();
  await panel.getByLabel('结案说明').fill('核实凭证缺失');
  await panel.getByRole('button', {name: '确认不回补并结案'}).click();
  await expect(panel.getByText('暂无待结案的库存核对事项。')).toBeVisible();
  await panel.getByRole('button', {name: '已结案'}).click();
  await expect(panel.getByText('核实凭证缺失', {exact: true})).toBeVisible();
  expect(app.requests.filter(call => call.method === 'POST').map(call => call.path)).toEqual([base + '/' + row.receipt_id + '/close']);
  expect(app.errors).toEqual([]);
});
