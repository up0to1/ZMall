const { test, expect, noOverflow } = require('./fixtures.cjs');

test('retries an uncertain purchase registration with the same idempotency key', async ({ app }) => {
  const sku = { item_id: 71, product_name: '采购重试测试商品', sku_id: '7101', sku_name: '蓝色 / M', stock_qty: 4,
    sales_30d_qty: 3, in_transit_qty: 0, recommended_qty: 8, blocked_reasons: [], policy: null };
  let attempts = 0;
  app.on('GET', '/items/admin/replenishment/overview', ({ respond }) => respond({ items: [sku], sales_quality: 'complete' }));
  app.on('GET', '/items/admin/replenishment/purchases', ({ respond }) => respond({ items: [] }));
  app.on('GET', '/items/admin/replenishment/receipts', ({ respond }) => respond({ items: [] }));
  app.on('POST', '/items/admin/replenishment/purchases', ({ respond }) => {
    if (++attempts === 1) return respond({ message: 'response lost after commit' }, 503);
    return respond({ purchase_id: 'purchase-fixture-1', purchase_line_id: 'line-fixture-1', sku_id: 7101, ordered_qty: 8, status: 'REGISTERED' });
  });

  await app.page.goto('/admin/index.html');
  const drawer = app.page.getByRole('button', { name: /打开.*导航|展开.*导航|打开.*菜单/ });
  if (await drawer.isVisible()) await drawer.click();
  await app.page.getByRole('menuitem', { name: '补货与采购', exact: true }).click();
  await expect(app.page.getByRole('heading', { name: '补货与采购' })).toBeVisible();
  await app.page.locator('.page-card').first().locator('.page-header').getByRole('button', { name: '登记采购', exact: true }).click();
  const dialog = app.page.getByRole('dialog', { name: '登记采购' });
  await expect(dialog).toBeVisible();

  // Set the date-picker value through the Vue form model; both writes still go through the rendered dialog action.
  await app.page.evaluate(() => {
    const page = document.querySelector('#app').__vue__.$refs.goodsReplenishment;
    page.purchaseForm = { skuId: 7101, orderedQty: 8, etaAt: '2026-12-01T10:00:00' };
  });
  await dialog.getByRole('button', { name: '登记采购单' }).click();
  await expect.poll(() => attempts).toBe(1);
  await expect(dialog).toBeVisible();
  await dialog.getByRole('button', { name: '登记采购单' }).click();
  await expect.poll(() => attempts).toBe(2);
  await expect(dialog).not.toBeVisible();

  const writes = app.requests.filter(call => call.method === 'POST' && call.path === '/items/admin/replenishment/purchases');
  expect(writes).toHaveLength(2);
  expect(writes[0].headers['idempotency-key']).toBeTruthy();
  expect(writes[1].headers['idempotency-key']).toBe(writes[0].headers['idempotency-key']);
  expect(writes[1].body).toMatchObject({ skuId: 7101, orderedQty: 8, etaAt: '2026-12-01T10:00:00' });
  await noOverflow(app.page);
});
