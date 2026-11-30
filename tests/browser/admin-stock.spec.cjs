const { test, expect, noOverflow } = require('./fixtures.cjs');

test('SKU stock adjustment stays scoped and retries an uncertain response with the same operation key', async ({ app }) => {
  const row = { itemId: 71, productName: 'SKU库存联调衬衫', itemStatus: 1, skuId: 7101,
    skuCode: 'SHIRT-BLUE-M', skuName: '蓝色 / M', price: 12900, stock: 4, revision: 6, skuStatus: 1 };
  let writes = 0;
  app.on('GET', '/shop/onboarding/my-shop-state', ({ respond }) => respond({ state: 'ACTIVE' }));
  app.on('GET', '/items/admin/stock/skus', ({ respond }) => respond({ total: 1, pages: 1, list: [row] }));
  app.on('PUT', '/items/admin/stock/skus/7101', ({ respond }) => {
    if (++writes === 1) return respond({ message: 'response lost after commit' }, 503);
    return respond({ status: 'SUCCEEDED', resourceRevisions: { '7101': 7 } });
  });

  await app.page.goto('/admin/index.html');
  const drawer = app.page.getByRole('button', { name: /打开.*导航|展开.*导航|打开.*菜单/ });
  if (await drawer.isVisible()) await drawer.click();
  await app.page.getByRole('menuitem', { name: '库存管理', exact: true }).click();
  await expect(app.page.getByText('库存按具体 SKU 管理')).toBeVisible();
  await expect(app.page.getByRole('button', { name: '查看待核对记录' })).toBeVisible();
  await expect(app.page.getByText('SHIRT-BLUE-M')).toBeVisible();

  await app.page.getByRole('button', { name: '调整库存', exact: true }).click();
  const dialog = app.page.getByRole('dialog', { name: '调整 SKU 库存' });
  await expect(dialog).toBeVisible();
  await app.page.evaluate(() => {
    document.querySelector('#app').__vue__.$refs.goodsStock.targetStock = 8;
  });
  await dialog.getByRole('button', { name: '确认', exact: true }).click();
  await expect.poll(() => writes).toBe(1);
  await expect(dialog).toBeVisible();
  await dialog.getByRole('button', { name: '确认', exact: true }).click();
  await expect.poll(() => writes).toBe(2);
  await expect(dialog).not.toBeVisible();

  const adjustments = app.requests.filter(call => call.method === 'PUT' && call.path === '/items/admin/stock/skus/7101');
  expect(adjustments).toHaveLength(2);
  expect(adjustments[0].headers['idempotency-key']).toBeTruthy();
  expect(adjustments[1].headers['idempotency-key']).toBe(adjustments[0].headers['idempotency-key']);
  expect(adjustments[0].body).toEqual({ targetStock: 8, expectedRevision: 6 });
  expect(app.requests.some(call => /\/items\/admin\/stock\/(?:mode|page|low|adjust)(?:[/?]|$)/.test(call.path))).toBe(false);
  await noOverflow(app.page);
});
