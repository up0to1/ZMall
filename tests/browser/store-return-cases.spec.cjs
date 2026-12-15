const { test, expect } = require('./fixtures.cjs');

const order = { id: '9007199254740993', status: 3, orderType: 1, packageAware: true,
  totalFee: 15000, itemCount: 2, statusText: '已发货' };
const parcel = { id: '9007199254740995', status: 3, paidAmount: 15000, refundedAmount: 0,
  returnCaseFlow: true, items: [{ id: '9007199254740996', itemId: 9, num: 2, name: '针织衫' }] };
const current = { case_id: '9007199254740997', status: 'PENDING_APPROVAL', version: 1, reason: '尺码不合适',
  carrier: null, tracking_number: null,
  lines: [{ order_detail_id: parcel.items[0].id, requested_quantity: 2, received_quantity: 0 }] };

test('buyer pages returns and refund batches independently with exact identifiers', async ({ app }) => {
  const path = `/orders/${order.id}/packages/${parcel.id}/returns/${current.case_id}/freight`;
  app.on('GET', path, ({ respond }) => respond({state:'NONE'}));
  app.on('POST', path, ({ call, respond }) => {
    expect(call.body).toEqual({ version:1, amountMinor:1050 });
    return respond({state:'REQUESTED',amountMinor:1050});
  });
  app.on('GET', '/orders/user/page', ({ respond }) => respond({ list: [{ ...order, packages: [parcel] }], total: 1 }));
  app.on('GET', '/orders/' + order.id + '/review-lines', ({ respond }) => respond([]));
  app.on('GET', '/items', ({ respond }) => respond([]));
  app.on('GET', '/orders/' + order.id + '/packages', ({ respond }) => respond([parcel]));
  app.on('POST', '/orders/returns', ({ call, respond }) => {
    const before = call.url.searchParams.get('before');
    if (call.body.action === 'list') {
      if (before) expect(before).toBe(current.case_id);
      return respond({can_open: false, available_lines: [], truncated: !before, return_cases: [before
        ? {...current, case_id:'9007199254740996', status:'REJECTED', closure_note:'无法确认付款'}
        : {...current,status:'AWAITING_RECEIPT',carrier:'快递',tracking_number:'T01'}]});
    }
    expect(call.body.action).toBe('refunds');
    if (before) expect(before).toBe('9007199254740999');
    return respond({order_id:order.id, package_id:parcel.id, truncated:!before, refund_batches:[{
      case_id:current.case_id, receipt_id:before ? '9007199254740998' : '9007199254740999',
      status:'SETTLED', refunded_minor:before ? 2500 : 3500}]});
  });
  await app.page.goto('/order.html');
  const panel = app.page.getByRole('region', {name:'回寄售后', exact:true});
  await panel.getByRole('button', {name:'回寄售后', exact:true}).click();
  await panel.getByPlaceholder('按实际支付填写').fill('10.50');
  await panel.getByRole('button', {name:'申报运费'}).click();
  await expect(panel.getByText('回寄运费 ¥10.50 · 待店主确认')).toBeVisible();
  await panel.getByRole('button', {name:'加载更早回寄记录'}).click();
  await expect(panel.getByText(/平台结案说明：无法确认付款/)).toBeVisible();
  await panel.getByRole('button', {name:'加载更早退款批次'}).click();
  await expect(panel.getByText('¥25.00')).toBeVisible();
  await expect(panel.getByText('¥35.00')).toBeVisible();
  await expect(panel.getByRole('button', {name:/加载更早/})).toHaveCount(0);
});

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
  let freight = {state:'REQUESTED',amountMinor:1050};
  app.on('GET', base + '/' + row.case_id + '/freight', ({ respond }) => respond(freight));
  app.on('POST', base + '/' + row.case_id + '/freight', ({ call, respond }) => {
    expect(call.body).toEqual({version:3,amountMinor:1050,accept:true});
    freight = {...freight,state:'APPROVED'};
    return respond(freight);
  });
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
  await panel.getByRole('button', {name:'核对运费'}).click();
  expect(freight.state).toBe('REQUESTED');
  await panel.getByRole('button', {name:'确认承担 ¥10.50'}).click();
  await expect(panel.getByText(/已确认，全部实收并核验后自动转账/)).toBeVisible();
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
    if (call.body.action === 'refunds') return respond({order_id: order.id, package_id: parcel.id, refund_batches: [], truncated: false});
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
  await expect(panel.getByText('回寄运费须申报并确认，全部实收后按确认金额退至余额。', { exact: true })).toBeVisible();
  await panel.getByRole('spinbutton').fill('1');
  await panel.getByLabel('退货原因').fill('尺码不合适');
  await panel.getByRole('button', { name: '确认提交', exact: true }).click();
  await expect(panel.getByText('待商家审核', { exact: true })).toBeVisible();
  expect(app.requests.some(call => call.method === 'PUT' && call.path.endsWith('/return'))).toBe(false);
  expect(app.errors).toEqual([]);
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
  app.on('GET', base, ({ call, respond }) => {
    const before = call.url.searchParams.get('before');
    if (before) expect(before).toBe(current.case_id);
    return respond({can_open: false, available_lines: [], return_cases: [{...current, status:'COMPLETED',
      case_id: before ? '9007199254740996' : current.case_id}], truncated:!before});
  });
  app.on('GET', base + '/receipts', ({ call, respond }) => {
    const before = call.url.searchParams.get('before');
    if (before) expect(before).toBe(batch.receipt_id);
    return respond({receipt_batches: [before ? {...batch, receipt_id:'9007199254740998',
      inventory_review_status:null, inventory_status:'RESTORED'} : batch], truncated:!before});
  });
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
  await panel.getByRole('button', {name:'加载更早回寄记录'}).click();
  await expect(panel.getByText('售后单 9007199254740996')).toBeVisible();
  await panel.getByRole('button', {name:'加载更早实收批次'}).click();
  await expect(panel.getByText(/批次 9007199254740998/)).toBeVisible();
  await panel.getByRole('button', {name: '提交凭证缺失说明'}).click();
  await panel.getByLabel('凭证缺失说明').fill('缺少原始 SKU 扣减凭证');
  await panel.getByRole('button', {name: '提交平台核对'}).click();
  await expect(panel.getByText('待平台管理员结案')).toBeVisible();
  await expect(panel.getByRole('button', {name: '提交凭证缺失说明'})).toHaveCount(0);
  expect(app.requests.filter(call => call.method === 'POST' && call.path.startsWith(base)).map(call => call.path))
    .toEqual([base + '/inventory-explanation']);
  expect(app.errors).toEqual([]);
});
