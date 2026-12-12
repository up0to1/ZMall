const { test, expect, item, sku, skus, deferred, noOverflow } = require('./fixtures.cjs');

test('search restores SKU color, size and availability from the URL', async ({ app }) => {
  app.on('POST', '/search/filters', ({ respond }) => respond({
    category: ['上衣'], brand: ['测试品牌'], color: ['白色', '蓝色'], skuSize: ['M', 'L'], style: ['休闲'],
  }));
  await app.page.goto('/search.html?skuSize=M&inStock=true');
  await expect(app.page.getByRole('region', { name: '商品结果' })).toContainText(item.name);
  const initial = app.requests.filter(r => r.path === '/search/list').at(-1).url.searchParams;
  expect(initial.get('skuSize')).toBe('M');
  expect(initial.get('inStock')).toBe('true');
  const filters = app.page.locator('details.commerce-filters');
  if (!await filters.getAttribute('open') && !await filters.evaluate(element => element.open)) {
    await filters.locator('summary').click();
  }
  await app.page.getByRole('button', { name: '清除筛选：库存' }).click();
  await expect(app.page).not.toHaveURL(/inStock/);
});

test('home error can be retried and keyboard search preserves the normalized keyword', async ({ app }) => {
  let attempt = 0;
  app.on('GET', '/search/list', ({ respond }) => ++attempt === 1 ? respond({ msg: 'unavailable' }, 503) : respond({ list: [item], total: 1, pages: 1 }));
  await app.page.goto('/index.html');
  await expect(app.page.getByRole('heading', { name: '暂时无法加载商品' })).toBeVisible();
  await app.page.getByRole('button', { name: '重新加载', exact: true }).click();
  await expect(app.page.getByRole('link', { name: item.name, exact: true }).last()).toBeVisible();
  await noOverflow(app.page);
  await app.page.getByRole('searchbox', { name: '搜索服装' }).fill('  男士 西装  ');
  await app.page.getByRole('searchbox', { name: '搜索服装' }).press('Enter');
  await expect(app.page).toHaveURL(/search.html\?key=/);
  expect(new URL(app.page.url()).searchParams.get('key')).toBe('男士 西装');
  await expect(app.page.getByRole('region', { name: '商品结果' })).toContainText(item.name);
  await noOverflow(app.page);
});

test('SKU failure blocks both purchase buttons and retry recovers their real DOM states', async ({ app }) => {
  let attempt = 0;
  const gate = deferred();
  app.on('GET', '/skus/by-spu/9', async ({ respond }) => {
    if (++attempt === 1) { await gate.promise; return respond({ msg: 'unavailable' }, 503); }
    return respond([sku]);
  });
  await app.page.goto('/item-detail.html?id=9');
  const add = app.page.getByRole('button', { name: /加入购物车|正在确认规格/ }).first();
  const buy = app.page.getByRole('button', { name: '立即购买', exact: true });
  await expect(buy).toBeDisabled();
  gate.resolve();
  await expect(app.page.locator('p.commerce-error').filter({ hasText: '暂时无法确认商品规格' })).toBeVisible();
  await expect(add).toBeDisabled();
  await expect(buy).toBeDisabled();
  await app.page.getByRole('button', { name: '重试', exact: true }).click();
  await expect(add).toBeEnabled();
  await expect(buy).toBeEnabled();
  await noOverflow(app.page);
});

test('SKU picker updates exact price and stock, disables sold-out options, and adds the selected SKU', async ({ app }) => {
  await app.page.goto('/item-detail.html?id=9');
  await expect(app.page.getByRole('group', { name: '选择颜色' })).toBeVisible();
  await expect(app.page.getByRole('button', { name: 'L', exact: true })).toBeDisabled();
  await expect(app.page.locator('.detail-price')).toHaveText('￥159.00');
  await app.page.getByRole('button', { name: '蓝色', exact: true }).click();
  await expect(app.page.locator('.detail-price')).toHaveText('￥179.00');
  await expect(app.page.locator('.detail-meta')).toContainText('库存：1');
  await app.page.getByRole('button', { name: '加入购物车', exact: true }).click();
  await expect.poll(() => app.requests.filter(r => r.path === '/carts' && r.method === 'POST').length).toBe(1);
  expect(app.cart[0].skuId).toBe(111);
  await noOverflow(app.page);
});

test('comment pagination uses the page count returned by the server', async ({ app }) => {
  app.on('GET', '/comments/item/9', ({ respond }) => respond({ list: [], total: 21, pages: 4 }));
  await app.page.goto('/item-detail.html?id=9');

  const pagination = app.page.locator('.comment-pagination');
  await expect(pagination).toContainText('共 21 条 / 共 4 页');
  await pagination.getByRole('link', { name: '下一页' }).click();
  await expect.poll(() => app.requests.filter(request => request.path === '/comments/item/9').length).toBe(2);
  await pagination.getByRole('link', { name: '4', exact: true }).click();
  await expect.poll(() => app.requests.filter(request => request.path === '/comments/item/9').length).toBe(3);
  expect(app.requests.filter(request => request.path === '/comments/item/9')[2].url.searchParams.get('page')).toBe('4');
  await noOverflow(app.page);
});

test('buy now carries the selected SKU into checkout and uses its live quote', async ({ app }) => {
  await app.page.goto('/item-detail.html?id=9');
  await app.page.getByRole('button', { name: '蓝色', exact: true }).click();
  await app.page.getByRole('button', { name: '立即购买', exact: true }).click();
  await expect(app.page).toHaveURL(/order-confirm\.html\?id=9&skuId=111/);
  await expect(app.page.locator('.commerce-summary')).toContainText('179.00');
  expect(app.requests.some(r => r.path === '/skus/111' && r.method === 'GET')).toBe(true);
});

test('checkout rejects an unknown SKU instead of falling back to the SPU price', async ({ app }) => {
  app.on('GET', '/skus/999', ({ respond }) => respond(null));
  await app.page.goto('/order-confirm.html?id=9&skuId=999');
  await expect(app.page.getByText('所选规格不存在，价格与库存暂无法确认。')).toBeVisible();
  await expect(app.page.getByRole('button', { name: '提交订单', exact: true })).toBeDisabled();
});

test('product selection adds the SKU then checks out with current SKU price and bounded quantity', async ({ app }) => {
  await app.page.goto('/search.html?key=衬衫');
  await app.page.getByRole('link', { name: item.name, exact: true }).last().click();
  await expect(app.page.getByRole('button', { name: '加入购物车', exact: true })).toBeEnabled();
  await app.page.getByRole('button', { name: '加入购物车', exact: true }).click();
  await expect.poll(() => app.requests.filter(r => r.path === '/carts' && r.method === 'POST').length).toBe(1);
  expect(app.cart[0].skuId).toBe(109);
  await app.page.getByRole('link', { name: '购物车', exact: true }).click();
  await expect(app.page.getByRole('button', { name: '继续结算' })).toBeEnabled();
  await expect(app.page.getByRole('spinbutton', { name: item.name + ' 数量', exact: true })).toHaveValue('1');
  await app.page.getByRole('button', { name: '增加 ' + item.name + ' 数量' }).click();
  await expect(app.page.getByRole('spinbutton', { name: item.name + ' 数量', exact: true })).toHaveValue('2');
  await expect(app.page.getByRole('button', { name: '增加 ' + item.name + ' 数量' })).toBeDisabled();
  await expect(app.page.getByRole('complementary', { name: '结算摘要' })).toContainText('318.00');
  await noOverflow(app.page);
  await app.page.getByRole('button', { name: '继续结算' }).click();
  await expect(app.page.getByRole('heading', { name: '确认订单', exact: true })).toBeVisible();
  await expect(app.page.getByRole('button', { name: '提交订单', exact: true })).toBeEnabled();
  await expect(app.page.getByRole('complementary', { name: '订单摘要' })).toContainText('318.00');
  await noOverflow(app.page);
});

test('lost checkout response is retried with the original idempotency key and payload across reload', async ({ app }) => {
  const submitted = [];
  app.on('POST', '/orders', ({ call, respond, route }) => {
    submitted.push(call);
    if (submitted.length === 1) return respond({ msg: 'reply lost' }, 503);
    return route.fulfill({ body: '9001' });
  });
  await app.page.goto('/order-confirm.html?id=9');
  await expect(app.page.getByRole('button', { name: '提交订单', exact: true })).toBeEnabled();
  await app.page.getByRole('button', { name: '提交订单', exact: true }).click();
  await expect(app.page.getByRole('button', { name: '重试上一笔提交' })).toBeVisible();
  await app.page.reload();
  await app.page.getByRole('button', { name: '重试上一笔提交' }).click();
  await expect(app.page).toHaveURL(/pay.html\?id=9001/);
  expect(submitted).toHaveLength(2);
  expect(submitted[1].body).toEqual(submitted[0].body);
  expect(submitted[0].headers['idempotency-key']).toBeTruthy();
  expect(submitted[1].headers['idempotency-key']).toBe(submitted[0].headers['idempotency-key']);
});

test('account menu is keyboard accessible and Escape returns focus on narrow and desktop layouts', async ({ app }) => {
  await app.page.goto('/index.html');
  const menu = app.page.locator('summary').filter({ hasText: '个人中心' });
  await menu.focus();
  await menu.press('Enter');
  await expect(app.page.getByRole('navigation', { name: '个人中心菜单' })).toBeVisible();
  await expect(app.page.getByRole('link', { name: '我的订单', exact: true })).toBeVisible();
  await menu.press('Escape');
  await expect(app.page.getByRole('navigation', { name: '个人中心菜单' })).not.toBeVisible();
  await expect(menu).toBeFocused();
  await noOverflow(app.page);
});

test('the storefront merchant entry opens the workbench login in a new tab', async ({ app }) => {
  await app.page.goto('/index.html');
  await app.page.locator('summary').filter({ hasText: '个人中心' }).click();
  const [workbench] = await Promise.all([
    app.page.waitForEvent('popup'),
    app.page.getByRole('link', { name: '商家入口', exact: true }).click(),
  ]);
  await expect(workbench).toHaveURL('/zm-refresh-admin/login.html');
  await expect(workbench.getByRole('heading', { name: 'ZMall 商家工作台' })).toBeVisible();
  await expect(workbench.getByRole('button', { name: /登\s*录/ })).toBeVisible();
  await workbench.close();
});

test('merchant login from the storefront stays in the workbench on sign-out', async ({ app }) => {
  app.on('POST', '/users/login', ({ respond }) => respond({ token: 'isolated-merchant', userId: 20, role: 2 }));
  await app.page.goto('/login.html');
  await app.page.getByLabel('用户名').fill('merchant-fixture');
  await app.page.getByLabel('密码', { exact: true }).fill('FixturePassword');
  await app.page.getByRole('button', { name: '登录', exact: true }).click();
  await expect(app.page).toHaveURL('/zm-refresh-admin/index.html');
  await expect(app.page.locator('#zma-main')).toBeVisible();
  await app.page.waitForFunction(() => typeof ZM !== 'undefined' && typeof ZM.logout === 'function');
  await app.page.evaluate(() => ZM.logout());
  await expect(app.page).toHaveURL('/zm-refresh-admin/login.html');
  await expect(app.page.getByRole('heading', { name: 'ZMall 商家工作台' })).toBeVisible();
});
