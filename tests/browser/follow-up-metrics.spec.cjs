const { test, expect, item, noOverflow } = require('./fixtures.cjs');

test('buyer follows up one specific purchased line and sees anonymous text', async ({ app, page }) => {
  let body;
  const targets = ['101', '102'].map((id, i) => ({ orderId: '9007199254740993', id, name: item.name + (i ? ' 蓝色' : ' 白色') }));
  app.on('GET', '/comments/mine/9', ({ respond }) => respond(targets));
  app.on('POST', '/comments/follow-up', ({ respond, call }) => { body = call.body; return respond(null); });
  app.on('GET', '/comments/item/9', ({ respond }) => respond({
    list: [{ id: '11', displayName: '匿名买家', content: '合身', rating: 5, followUp: body && body.content }], total: 1, pages: 1
  }));
  await page.goto('/item-detail.html?id=9');
  await page.getByRole('button', { name: '追加评价' }).click();
  await page.getByLabel('选择已评价商品').selectOption('102');
  await page.getByLabel('追评内容').fill('  洗后不褪色  ');
  await noOverflow(page);
  await page.getByRole('button', { name: '提交追评' }).click();
  await expect(page.locator('.comment-item')).toContainText('洗后不褪色');
  await expect(page.locator('.comment-item')).toContainText('匿名买家');
  expect(body).toEqual({ orderId: '9007199254740993', orderDetailId: '102', content: '洗后不褪色' });
});

test('reviewed package offers one follow-up until submitted', async ({ app, page }) => {
  const line = { id: '101', itemId: '9', name: item.name, num: 1, state: 'REVIEWED', canFollowUp: true };
  const parcel = { id: '401', status: 4, paidAmount: 15900, refundedAmount: 0, items: [line] };
  const order = { id: '9001', status: 6, statusText: '已评价', totalFee: 15900, itemCount: 1, packageAware: true, packages: [parcel] };
  app.on('GET', '/orders/user/page', ({ respond }) => respond({ list: [order], total: 1, pages: 1 }));
  app.on('GET', '/orders/9001/review-lines', ({ respond }) => respond([line]));
  app.on('GET', '/items', ({ respond }) => respond([item]));
  app.on('POST', '/comments/follow-up', ({ respond, call }) => {
    expect(call.body).toEqual({ orderId: '9001', orderDetailId: '101', content: '穿着舒适' });
    line.canFollowUp = false;
    return respond(null);
  });
  await page.goto('/order.html');
  await page.getByRole('button', { name: '追加评价' }).click();
  await page.getByLabel('追评内容').fill('穿着舒适');
  await page.getByRole('button', { name: '提交追评' }).click();
  await expect(page.getByText('已提交追评')).toBeVisible();
  await expect(page.getByRole('button', { name: '追加评价' })).toHaveCount(0);
  await noOverflow(page);
});

test('merchant sees sequential conversion and unit returns separately from refunds', async ({ app, page }) => {
  app.on('GET', '/orders/merchant/insights', ({ respond }) => respond({
    paidOrders: 4, refundedOrders: 1, buyers: 3, repeatBuyers: 1, activeSkus: 5, sellingSkus: 2,
    skuSales: [], paidUnits: '10', returnedUnits: '2',
    funnel: { viewers: '100', cartBuyers: 40, orderingBuyers: 10, payingBuyers: 8 }
  }));
  await page.goto('/admin/index.html');
  await expect(page.locator('.shop-funnel li')).toHaveCount(4);
  await expect(page.locator('.shop-funnel')).toContainText('上一步转化 80.0%');
  await expect(page.locator('.shop-conversion')).toContainText('浏览至支付 8.0%');
  await expect(page.locator('.shop-conversion')).toContainText('实物退货率 20.0%');
  await expect(page.locator('.shop-conversion')).toContainText('退款订单率 25.0%');
  await noOverflow(page);
});
