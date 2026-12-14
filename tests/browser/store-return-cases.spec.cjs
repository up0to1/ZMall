const { test, expect } = require('./fixtures.cjs');

const order = { id: '9007199254740993', status: 3, orderType: 1, packageAware: true,
  totalFee: 15000, itemCount: 2, statusText: '已发货' };
const parcel = { id: '9007199254740995', status: 3, paidAmount: 15000, refundedAmount: 0,
  returnCaseFlow: true, items: [{ id: '9007199254740996', itemId: 9, num: 2, name: '针织衫' }] };
const current = { case_id: '9007199254740997', status: 'PENDING_APPROVAL', version: 1, reason: '尺码不合适',
  carrier: null, tracking_number: null,
  lines: [{ order_detail_id: parcel.items[0].id, requested_quantity: 2, received_quantity: 0 }] };

test('merchant approves without refunding and checks an uncertain partial receipt without another write', async ({ app }) => {
  const row = structuredClone(current);
  const overview = () => ({ can_open: false, available_lines: [], return_cases: [row], truncated: false });
  const base = `/orders/merchant/${order.id}/packages/${parcel.id}/returns`;
  let batch = null;
  app.on('GET', '/orders/merchant/sales-trend', ({ respond }) => respond([]));
  app.on('GET', '/orders/merchant/top-items', ({ respond }) => respond([]));
  app.on('GET', '/orders/merchant/page', ({ respond }) => respond({ list: [order], total: 1 }));
  app.on('GET', '/orders/merchant/' + order.id, ({ respond }) => respond(order));
  app.on('GET', '/orders/merchant/' + order.id + '/packages', ({ respond }) => respond([parcel]));
  app.on('GET', base, ({ respond }) => respond(overview()));
  app.on('GET', base + '/receipts', ({ respond }) => respond({ receipt_batches: batch ? [batch] : [], truncated: false }));
  app.on('POST', base + '/decision', ({ call, respond }) => {
    expect(call.body).toEqual({ approved: true, case_id: row.case_id, version: 1, accept: true });
    Object.assign(row, { status: 'AWAITING_WAYBILL', version: 2 });
    return respond({ return_case: row });
  });
  app.on('POST', base + '/receipt', ({ call, respond }) => {
    expect(call.body).toEqual({ approved: true, case_id: row.case_id, version: 3, request_key: expect.any(String),
      lines: [{ order_detail_id: parcel.items[0].id, quantity: 1 }] });
    batch = { receipt_id: '9007199254740999', case_id: row.case_id, request_key: call.body.request_key, status: 'PENDING',
      refunded_minor: null, inventory_status: 'WAITING' };
    return respond(null, 503);
  });
  app.on('GET', base + '/' + row.case_id + '/receipt', ({ call, respond }) => {
    expect(call.url.searchParams.get('request_key')).toBe(batch.request_key);
    Object.assign(batch, { status: 'SETTLED', refunded_minor: 7500, inventory_status: 'QUEUED' });
    Object.assign(row, { status: 'PARTIALLY_RECEIVED', version: 4 });
    row.lines[0].received_quantity = 1;
    return respond({ receipt: batch });
  });

  await app.page.goto('/admin/index.html');
  const toggle = app.page.locator('#zma-nav-toggle');
  if (await toggle.isVisible()) await toggle.click();
  await app.page.locator('#zma-navigation').getByRole('menuitem', { name: '订单列表', exact: true }).click();
  await app.page.getByRole('button', { name: '详情', exact: true }).click();
  const panel = app.page.getByRole('region', { name: '回寄售后', exact: true });
  await panel.getByRole('button', { name: '回寄售后', exact: true }).click();
  await panel.getByRole('button', { name: '同意回寄', exact: true }).click();
  expect(app.requests.filter(call => call.method === 'POST' && call.path.startsWith(base))).toHaveLength(0);
  await expect(panel.getByText('同意后买家可填写回寄运单，此步不会退款。')).toBeVisible();
  await panel.getByRole('button', { name: '确认提交', exact: true }).click();
  await expect(panel.getByText('待填写回寄运单')).toBeVisible();
  Object.assign(row, { status: 'AWAITING_RECEIPT', version: 3, carrier: '验收物流', tracking_number: 'RETURN-1' });
  await panel.getByRole('button', { name: '刷新回寄状态', exact: true }).click();
  await panel.getByRole('button', { name: '登记本批实收', exact: true }).click();
  await panel.getByRole('spinbutton').fill('1');
  await panel.getByRole('button', { name: '确认实收并处理退款', exact: true }).click();
  await expect(panel.getByText('实收结果未确认，请核对原批次，不要再提交。')).toBeVisible();
  await expect(panel.getByRole('button', { name: '登记本批实收', exact: true })).toHaveCount(0);
  await panel.getByRole('button', { name: '查询原实收批次', exact: true }).click();
  const summary = panel.locator('p').filter({ hasText: '批次 9007199254740999' });
  await expect(summary).toContainText('退款已确认');
  await expect(summary).toContainText('库存待回补');
  expect(app.requests.filter(call => call.method === 'POST' && call.path.endsWith('/receipt'))).toHaveLength(1);
  expect(app.errors).toEqual([]);
});

test('native buyer submits quantities on the new return form, not the old shipped endpoint', async ({ app }) => {
  let opened = false;
  app.on('GET', '/orders/user/page', ({ respond }) => respond({ list: [{ ...order, packages: [parcel] }], total: 1 }));
  app.on('GET', '/orders/' + order.id + '/review-lines', ({ respond }) => respond([]));
  app.on('GET', '/items', ({ respond }) => respond([]));
  app.on('GET', '/orders/' + order.id + '/packages', ({ respond }) => respond([parcel]));
  app.on('POST', '/orders/returns', ({ call, respond }) => {
    expect(call.body.order_id).toBe(order.id);
    expect(call.body.package_id).toBe(parcel.id);
    if (call.body.action === 'refunds') return respond({ order_id: order.id, package_id: parcel.id, refund_batches: [], truncated: false });
    if (call.body.action === 'list') return respond({ can_open: !opened, truncated: false,
      available_lines: opened ? [] : [{ order_detail_id: parcel.items[0].id, title: '针织衫', available_quantity: 2 }],
      return_cases: opened ? [current] : [] });
    expect(call.body).toMatchObject({ action: 'open', approved: true, reason: '尺码不合适',
      lines: [{ order_detail_id: parcel.items[0].id, quantity: 1 }] });
    opened = true;
    return respond({ return_case: current });
  });
  await app.page.goto('/order.html');
  await expect(app.page.getByRole('button', { name: '申请退货', exact: true })).toHaveCount(0);
  const panel = app.page.getByRole('region', { name: '回寄售后', exact: true });
  await panel.getByRole('button', { name: '回寄售后', exact: true }).click();
  await panel.getByRole('button', { name: '申请回寄退货', exact: true }).click();
  await expect(panel.getByText('寄回商品的运费不自动结算。如有争议，请联系 ZMall 平台核对。', { exact: true })).toBeVisible();
  await panel.getByRole('spinbutton').fill('1');
  await panel.getByLabel('退货原因').fill('尺码不合适');
  await panel.getByRole('button', { name: '确认提交', exact: true }).click();
  await expect(panel.getByText('待商家审核', { exact: true })).toBeVisible();
  expect(app.requests.some(call => call.method === 'PUT' && call.path.endsWith('/return'))).toBe(false);
  expect(app.errors).toEqual([]);
});

test('native buyer sees settled refund amounts and no predicted amounts', async ({ app }) => {
  app.on('GET', '/orders/user/page', ({ respond }) => respond({ list: [{ ...order, packages: [parcel] }], total: 1 }));
  app.on('GET', '/orders/' + order.id + '/review-lines', ({ respond }) => respond([]));
  app.on('GET', '/items', ({ respond }) => respond([]));
  app.on('POST', '/orders/returns', ({ call, respond }) => {
    if (call.body.action === 'list') return respond({ can_open:false, available_lines:[], return_cases:[current] });
    expect(call.body).toEqual({ order_id:order.id, package_id:parcel.id, action:'refunds' });
    return respond({ order_id:order.id, package_id:parcel.id, truncated:true, refund_batches:[
      { receipt_id:'9007199254740999', status:'SETTLED', refunded_minor:2500 },
      { receipt_id:'9007199254740998', status:'PENDING', refunded_minor:9899 },
    ] });
  });
  await app.page.goto('/order.html');
  await app.page.getByRole('button', { name:'回寄售后', exact:true }).click();
  const history = app.page.getByRole('region', { name:'分批退款明细', exact:true });
  await expect(history.getByRole('listitem').filter({ hasText:'退款已确认' }).getByText('¥25.00', { exact:true })).toBeVisible();
  await expect(history.getByText(/退款待核对/)).toBeVisible();
  await expect(history.getByText(/¥98.99/)).toHaveCount(0);
  await expect(history.getByText('仅展示最近退款批次。')).toBeVisible();
});

test('merchant explains a missing deduction in the original receipt batch without another refund', async ({ app }) => {
  const base = `/orders/merchant/${order.id}/packages/${parcel.id}/returns`;
  const batch = {receipt_id: '9007199254740999', case_id: current.case_id, status: 'SETTLED', refunded_minor: 7500,
    inventory_status: 'NEEDS_REVIEW', inventory_review_status: 'AWAITING_EXPLANATION'};
  app.on('GET', '/orders/merchant/sales-trend', ({ respond }) => respond([]));
  app.on('GET', '/orders/merchant/top-items', ({ respond }) => respond([]));
  app.on('GET', '/orders/merchant/page', ({ respond }) => respond({ list: [order], total: 1 }));
  app.on('GET', '/orders/merchant/' + order.id, ({ respond }) => respond(order));
  app.on('GET', '/orders/merchant/' + order.id + '/packages', ({ respond }) => respond([parcel]));
  app.on('GET', base, ({ respond }) => respond({can_open: false, available_lines: [], return_cases: [], truncated: false}));
  app.on('GET', base + '/receipts', ({ respond }) => respond({receipt_batches: [batch], truncated: false}));
  app.on('POST', base + '/inventory-explanation', ({ call, respond }) => {
    expect(call.body).toEqual({receipt_id: batch.receipt_id, note: '缺少原始 SKU 扣减凭证'});
    Object.assign(batch, {inventory_review_status: 'AWAITING_PLATFORM', inventory_explanation: call.body.note});
    return respond({recorded: true});
  });
  await app.page.goto('/admin/index.html');
  const toggle = app.page.locator('#zma-nav-toggle');
  if (await toggle.isVisible()) await toggle.click();
  await app.page.locator('#zma-navigation').getByRole('menuitem', {name: '订单列表', exact: true}).click();
  await app.page.getByRole('button', {name: '详情', exact: true}).click();
  const panel = app.page.getByRole('region', {name: '回寄售后', exact: true});
  await panel.getByRole('button', {name: '回寄售后', exact: true}).click();
  await panel.getByRole('button', {name: '提交凭证缺失说明'}).click();
  await panel.getByLabel('凭证缺失说明').fill('缺少原始 SKU 扣减凭证');
  await panel.getByRole('button', {name: '提交平台核对'}).click();
  await expect(panel.getByText('待平台管理员结案')).toBeVisible();
  await expect(panel.getByRole('button', {name: '提交凭证缺失说明'})).toHaveCount(0);
  expect(app.requests.filter(call => call.method === 'POST' && call.path.startsWith(base)).map(call => call.path))
    .toEqual([base + '/inventory-explanation']);
  expect(app.errors).toEqual([]);
});
