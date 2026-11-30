const { test, expect, noOverflow, deferred } = require('./fixtures.cjs');

test('the AI model item picker preserves selections across result pages', async ({ app }) => {
  const firstItem = { id: 31, name: '跨页选择上衣', image: '/fixture-shirt.svg', category: '上衣', price: 12900, status: 1 };
  const secondItem = { id: 42, name: '跨页选择下装', image: '/fixture-shirt.svg', category: '下装', price: 15900, status: 1 };

  app.on('GET', '/items/admin/ai-model/system-images', ({ respond }) => respond([]));
  app.on('GET', '/items/admin/page', ({ call, respond }) => {
    const page = Number(call.url.searchParams.get('page') || 1);
    return respond({ list: page === 1 ? [firstItem] : [secondItem], total: 11, pages: 2 });
  });

  await app.page.goto('/admin/index.html');
  const drawer = app.page.getByRole('button', { name: /打开.*导航|展开.*导航|打开.*菜单/ });
  if (await drawer.isVisible()) await drawer.click();
  await app.page.getByRole('menuitem', { name: '生成模特图', exact: true }).click();
  await expect(app.page.getByRole('heading', { name: /AI 模特图生成/ })).toBeVisible();

  await app.page.getByRole('button', { name: /添加商品/ }).click();
  const dialog = app.page.getByRole('dialog', { name: '选择商品' });
  const firstRow = dialog.locator('.el-table__body-wrapper tbody tr').filter({ hasText: firstItem.name });
  await expect(firstRow).toBeVisible();
  await firstRow.locator('.el-checkbox__inner').click();

  await dialog.locator('.el-pagination .number').filter({ hasText: '2' }).click();
  const secondRow = dialog.locator('.el-table__body-wrapper tbody tr').filter({ hasText: secondItem.name });
  await expect(secondRow).toBeVisible();
  await secondRow.locator('.el-checkbox__inner').click();
  await expect(dialog.getByRole('button', { name: /确认（2\/3）/ })).toBeVisible();
  await dialog.getByRole('button', { name: /确认（2\/3）/ }).click();

  await expect(dialog).not.toBeVisible();
  const selectedItems = app.page.locator('.page-card').first();
  await expect(selectedItems.getByText(firstItem.name, { exact: true })).toBeVisible();
  await expect(selectedItems.getByText(secondItem.name, { exact: true })).toBeVisible();
  expect(app.requests.filter(request => request.path === '/items/admin/page' && request.method === 'GET')).toHaveLength(2);
  await noOverflow(app.page);
});

test('keeping the workbench open after task submission clears the previous generation draft', async ({ app }) => {
  const item = { id: 71, name: '连续生成测试上衣', image: '/fixture-shirt.svg', category: '上衣', price: 12900, status: 1 };
  const model = { id: 18, imageUrl: '/fixture-shirt.svg', gender: 'female', skinTone: 'fair', isDefault: 1 };
  let submittedBody;
  app.on('GET', '/items/admin/ai-model/system-images', ({ respond }) => respond({ list: [model], total: 1, pages: 1 }));
  app.on('GET', '/items/admin/page', ({ respond }) => respond({ list: [item], total: 1, pages: 1 }));
  app.on('GET', '/credits/balance/20', ({ respond }) => respond({ balance: 20, walletBalance: 10000, firstGiftReceived: true }));
  app.on('POST', '/items/admin/ai-model/generate', ({ call, respond }) => {
    submittedBody = call.body;
    return respond({ taskId: 'task-continue-001', queuePosition: 0 });
  });

  await app.page.goto('/admin/index.html');
  const drawer = app.page.getByRole('button', { name: /打开.*导航|展开.*导航|打开.*菜单/ });
  if (await drawer.isVisible()) await drawer.click();
  await app.page.getByRole('menuitem', { name: '生成模特图', exact: true }).click();
  await app.page.getByRole('button', { name: /添加商品/ }).click();
  const picker = app.page.getByRole('dialog', { name: '选择商品' });
  const row = picker.locator('.el-table__body-wrapper tbody tr').filter({ hasText: item.name });
  await expect(row).toBeVisible();
  await row.locator('.el-checkbox__inner').click();
  await picker.getByRole('button', { name: /确认（1\/3）/ }).click();
  await app.page.locator('.model-pick-card').click();
  await app.page.getByRole('button', { name: /生成 AI 模特图/ }).click();

  await expect(app.page.locator('.el-message-box')).toContainText('任务已提交');
  expect(submittedBody).toMatchObject({ itemIds: [71], modelImageId: 18, generationMode: 'single' });
  await app.page.getByRole('button', { name: '留在此页继续', exact: true }).click();
  await expect(app.page.locator('.page-card').first()).toContainText('选择商品（0/3）');
  await expect(app.page.locator('.page-card').first().getByText('暂未选择商品')).toBeVisible();
  await expect(app.page.locator('.model-pick-card.active')).toHaveCount(0);
  await app.page.getByRole('button', { name: /添加商品/ }).click();
  await expect(app.page.getByRole('dialog', { name: '选择商品' })).toContainText('确认（0/3）');
  await noOverflow(app.page);
});

test('a malformed model filter response clears stale cards and can be retried', async ({ app }) => {
  const female = { id: 21, imageUrl: '/fixture-shirt.svg', gender: 'female', skinTone: 'fair', isDefault: 1 };
  const male = { id: 22, imageUrl: '/fixture-shirt.svg', gender: 'male', skinTone: 'wheat', isDefault: 0 };
  let maleAttempts = 0;
  app.on('GET', '/items/admin/ai-model/system-images', ({ call, respond }) => {
    if (call.url.searchParams.get('gender') === 'male') {
      if (++maleAttempts === 1) return respond({ list: 'invalid-list', total: 1 });
      return respond({ list: [male], total: 1, pages: 1 });
    }
    return respond({ list: [female], total: 5, pages: 1 });
  });
  app.on('GET', '/credits/balance/20', ({ respond }) => respond({ balance: 20, walletBalance: 10000, firstGiftReceived: true }));

  await app.page.goto('/admin/index.html');
  const drawer = app.page.getByRole('button', { name: /打开.*导航|展开.*导航|打开.*菜单/ });
  if (await drawer.isVisible()) await drawer.click();
  await app.page.getByRole('menuitem', { name: '生成模特图', exact: true }).click();
  await expect(app.page.locator('.model-pick-card')).toHaveCount(1);
  await expect(app.page.getByRole('button', { name: '选择模特图 21' })).toBeVisible();

  const filter = app.page.locator('.search-bar').first();
  await filter.locator('.el-select').first().click();
  await app.page.locator('.el-select-dropdown:visible').getByText('男', { exact: true }).click();
  await filter.getByRole('button', { name: /筛选/ }).click();
  await expect(app.page.locator('[role="alert"]').filter({ hasText: '模特图数据异常，请重试' })).toBeVisible();
  await expect(app.page.locator('.model-pick-card')).toHaveCount(0);

  await app.page.getByRole('button', { name: '重试', exact: true }).click();
  await expect(app.page.getByRole('button', { name: '选择模特图 22' })).toBeVisible();
  await expect(app.page.getByRole('button', { name: '选择模特图 21' })).toHaveCount(0);
  expect(maleAttempts).toBe(2);
  await noOverflow(app.page);
});

test('the AI model balance keeps the newest refresh when the initial request returns late', async ({ app }) => {
  const releaseInitial = deferred();
  const initialResponseSent = deferred();
  let balanceRequests = 0;
  app.on('GET', '/items/admin/ai-model/system-images', ({ respond }) => respond([]));
  app.on('GET', '/credits/balance/20', async ({ respond }) => {
    if (++balanceRequests === 1) {
      await releaseInitial.promise;
      const response = await respond({ balance: 5, walletBalance: 1000, firstGiftReceived: false });
      initialResponseSent.resolve();
      return response;
    }
    return respond({ balance: 30, walletBalance: 5000, firstGiftReceived: true });
  });

  await app.page.goto('/admin/index.html');
  const drawer = app.page.getByRole('button', { name: /打开.*导航|展开.*导航|打开.*菜单/ });
  if (await drawer.isVisible()) await drawer.click();
  await app.page.getByRole('menuitem', { name: '生成模特图', exact: true }).click();
  await expect.poll(() => balanceRequests).toBe(1);
  await app.page.evaluate(() => {
    const page = document.querySelector('#app').__vue__.$refs.aiModelGenerate;
    page.onRecharged();
  });
  await expect.poll(() => balanceRequests).toBe(2);
  const balanceAlert = app.page.locator('.el-alert').filter({ hasText: 'Credits 余额：' });
  await expect(balanceAlert).toContainText('30');

  releaseInitial.resolve();
  await initialResponseSent.promise;
  await expect.poll(() => app.page.evaluate(() => document.querySelector('#app').__vue__.$refs.aiModelGenerate.creditsBalance)).toBe(30);
  await expect(balanceAlert).toContainText('30');
  await noOverflow(app.page);
});

test('the model pool filters owned uploads on the server and keeps page totals', async ({ app }) => {
  const mine = { id: 41, imageUrl: '/fixture-shirt.svg', gender: 'female', skinTone: 'fair', source: 0, mine: true, isActive: 0 };
  const shared = { id: 42, imageUrl: '/fixture-shirt.svg', gender: 'male', skinTone: 'wheat', source: 2, mine: false, isActive: 1 };
  let mineOnlyAttempts = 0;

  app.on('GET', '/items/admin/ai-model/system-images', ({ call, respond }) => {
    const mineOnly = call.url.searchParams.get('mineOnly') === 'true';
    if (mineOnly && ++mineOnlyAttempts === 1) return respond({ msg: 'temporary failure' }, 503);
    return respond({ list: mineOnly ? [mine] : [mine, shared], total: mineOnly ? 25 : 26, pages: 3 });
  });

  await app.page.goto('/admin/index.html');
  const drawer = app.page.getByRole('button', { name: /打开.*导航|展开.*导航|打开.*菜单/ });
  if (await drawer.isVisible()) await drawer.click();
  await app.page.getByRole('menuitem', { name: '模特图池', exact: true }).click();
  await expect(app.page.getByRole('heading', { name: '系统模特图池' })).toBeVisible();
  await expect(app.page.locator('.model-card')).toHaveCount(2);

  await app.page.locator('.search-bar .el-checkbox').filter({ hasText: '仅看我的上传' }).click();
  await expect(app.page.locator('div[role="alert"]:not(.el-alert)')).toContainText('模特图加载失败，请重试');
  await expect(app.page.locator('.model-card')).toHaveCount(0);
  await app.page.getByRole('button', { name: '重试', exact: true }).click();
  await expect(app.page.locator('.model-card')).toHaveCount(1);
  await expect(app.page.locator('.model-card')).toContainText('ID: 41');
  await expect(app.page.getByText('共 25 条 / 共 3 页，当前第 1 页')).toBeVisible();
  expect(app.requests.filter(request => request.path === '/items/admin/ai-model/system-images' && request.url.searchParams.get('mineOnly') === 'true')).toHaveLength(2);
  await noOverflow(app.page);
});

test('a failed model item search clears stale rows and recovers from the workbench retry', async ({ app }) => {
  const previousItem = { id: 51, name: '旧筛选商品', image: '/fixture-shirt.svg', category: '上衣', price: 12900, status: 1 };
  const filteredItem = { id: 62, name: '新筛选商品', image: '/fixture-shirt.svg', category: '下装', price: 15900, status: 1 };
  let failedSearchCount = 0;

  app.on('GET', '/items/admin/page', ({ call, respond }) => {
    const name = call.url.searchParams.get('name');
    if (name === '新筛选商品' && ++failedSearchCount === 1) return respond({ msg: 'temporary failure' }, 503);
    return respond({ list: name ? [filteredItem] : [previousItem], total: 1, pages: 1 });
  });
  app.on('GET', '/items/admin/ai-model/system-images', ({ respond }) => respond({ list: [], total: 0, pages: 0 }));

  await app.page.goto('/admin/index.html');
  const drawer = app.page.getByRole('button', { name: /打开.*导航|展开.*导航|打开.*菜单/ });
  if (await drawer.isVisible()) await drawer.click();
  await app.page.getByRole('menuitem', { name: '生成模特图', exact: true }).click();
  await app.page.getByRole('button', { name: /添加商品/ }).click();
  const dialog = app.page.getByRole('dialog', { name: '选择商品' });
  await expect(dialog.getByText(previousItem.name, { exact: true })).toBeVisible();

  await dialog.getByPlaceholder('商品名称').fill('新筛选商品');
  await dialog.locator('.search-bar .el-button--primary').click();
  await expect(dialog.getByText(previousItem.name, { exact: true })).toBeHidden();
  await expect(dialog.getByRole('alert')).toContainText('商品加载失败，请重试');
  await dialog.getByRole('button', { name: '重试加载', exact: true }).click();
  await expect(dialog.getByText(filteredItem.name, { exact: true })).toBeVisible();
  expect(app.requests.filter(request => request.path === '/items/admin/page' && request.url.searchParams.get('name') === '新筛选商品')).toHaveLength(2);
  await noOverflow(app.page);
});
