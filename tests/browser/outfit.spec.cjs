const { test, expect, item, deferred, noOverflow } = require('./fixtures.cjs');
const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jEAAAAABJRU5ErkJggg==', 'base64');

for (const mode of ['agent', 'product']) {
  test(`${mode}: an accepted outfit survives memory failure and can retry synchronization`, async ({ app }) => {
    const taskId = '550e8400-e29b-41d4-a716-446655440001';
    const memory = '/v1/outfit/agent/memory/' + taskId;
    let reads = 0;
    let retries = 0;
    app.on('GET', memory, ({ respond }) => respond({
      memorySyncStatus: retries ? 'synced' : (++reads === 1 ? 'pending' : 'failed'),
    }));
    app.on('POST', memory + '/retry', ({ respond }) => {
      retries++;
      return respond({ memorySyncStatus: 'pending' });
    });
    await app.page.routeWebSocket('**/ws/ai/**', ws => ws.close());
    const base = mode === 'agent' ? '/v1/outfit/agent' : '/v1/outfit';
    app.on('GET', base + '/result/' + taskId, ({ respond }) => respond({
      taskId, status: 'SUCCESS', accepted: true, outfitIndex: 0,
      outfits: [{ resultUrl: '/fixture-shirt.svg', items: [{ ...item, itemId: 9, isMain: true }] }],
    }));
    if (mode === 'agent') {
      await app.page.goto('/outfit-result.html?taskId=' + taskId);
    } else {
      app.on('POST', base + '/generate', ({ respond }) => respond({ taskId, status: 'PROCESSING' }));
      await app.page.goto('/outfit-product.html?id=9');
      await app.page.getByRole('button', { name: '立即生成', exact: true }).click();
    }
    await expect(app.page.getByText('搭配记忆待同步', { exact: true })).toBeVisible();
    await app.page.getByRole('button', { name: '重试同步' }).click();
    await expect(app.page.getByText('搭配记忆已同步', { exact: true })).toBeVisible();
    expect(retries).toBe(1);
    expect(app.requests.filter(r => r.path.endsWith('/feedback'))).toHaveLength(0);
  });
}

for (const url of ['/outfit-product.html?id=9', '/outfit-agent.html']) {
  test(`${url}: invalid uploads do not send requests and a 413 can be recovered by reselection`, async ({ app }) => {
    const gate = deferred();
    let upload = 0;
    app.on('POST', '/v1/outfit/photo', async ({ respond }) => {
      if (++upload === 1) { await gate.promise; return respond({ detail: '照片编码后超过服务限制' }, 413); }
      return respond({ photoSessionKey: 'fixture-photo-key' });
    });
    await app.page.goto(url);
    await app.page.getByRole('button', { name: /上传我的真人照片/ }).click();
    const input = app.page.locator('input[type=file]');
    await input.setInputFiles({ name: 'invalid.gif', mimeType: 'image/gif', buffer: Buffer.from('GIF89a') });
    await expect(app.page.locator('.photo-error')).toContainText('仅支持 JPG/PNG');
    expect(upload).toBe(0);
    await input.setInputFiles({ name: 'large.jpg', mimeType: 'image/jpeg', buffer: Buffer.alloc(10485761) });
    await expect(app.page.locator('.photo-error')).toContainText('图片不能超过 10MB');
    expect(upload).toBe(0);
    await input.setInputFiles({ name: 'photo.png', mimeType: 'image/png', buffer: png });
    await expect(app.page.locator('.photo-status')).toBeVisible();
    await expect(app.page.locator('.btn-ai-outfit').first()).toBeDisabled();
    gate.resolve();
    await expect(app.page.locator('.photo-error')).toContainText('照片编码后超过服务限制');
    await expect(app.page.locator('.photo-status')).toHaveCount(0);
    await input.setInputFiles({ name: 'retry.png', mimeType: 'image/png', buffer: png });
    await expect(app.page.getByRole('button', { name: '清除照片', exact: true })).toBeVisible();
    await expect(app.page.locator('.photo-error')).toHaveCount(0);
    expect(upload).toBe(2);
    expect(await app.page.evaluate(() => localStorage.getItem('outfit_photo_session'))).toBe('fixture-photo-key');
    await noOverflow(app.page);
  });
}

test('product task creation failure preserves the product and unlocks retry without a loading overlay', async ({ app }) => {
  app.on('POST', '/v1/outfit/generate', ({ respond }) => respond({ status: 'FAILED', taskId: 'failed-task', errorMsg: '测试任务生成失败' }));
  await app.page.goto('/outfit-product.html?id=9');
  const submit = app.page.getByRole('button', { name: '立即生成', exact: true });
  await expect(submit).toBeEnabled();
  await submit.click();
  await expect(app.page.locator('.toast').filter({ hasText: '测试任务生成失败' })).toBeVisible();
  await expect(submit).toBeEnabled();
  await expect(app.page.locator('.loading-overlay')).toHaveCount(0);
  await expect(app.page.getByText(item.name, { exact: true }).first()).toBeVisible();
  await submit.click();
  await expect.poll(() => app.requests.filter(r => r.path === '/v1/outfit/generate').length).toBe(2);
});

test('product polling 404 releases generation and a new task can be submitted', async ({ app }) => {
  await app.page.routeWebSocket('**/ws/ai/**', ws => ws.close());
  app.on('POST', '/v1/outfit/generate', ({ respond }) => respond({ taskId: 'expired-task', status: 'PROCESSING' }));
  app.on('GET', '/v1/outfit/result/expired-task', ({ respond }) => respond({ detail: '任务不存在' }, 404));
  await app.page.goto('/outfit-product.html?id=9');
  const submit = app.page.getByRole('button', { name: '立即生成', exact: true });
  await expect(submit).toBeEnabled();
  await submit.click();
  await expect(app.page.locator('.toast').filter({ hasText: '任务不存在或已过期' })).toBeVisible();
  await expect(app.page.locator('.loading-overlay')).toHaveCount(0);
  await expect(submit).toBeEnabled();
  expect(app.requests.filter(r => r.path === '/v1/outfit/result/expired-task')).toHaveLength(1);
  await submit.click();
  await expect.poll(() => app.requests.filter(r => r.path === '/v1/outfit/generate').length).toBe(2);
});

test('temporary polling failure retries the existing task and renders the recovered outfit', async ({ app }) => {
  let polls = 0;
  await app.page.routeWebSocket('**/ws/ai/**', ws => ws.close());
  app.on('POST', '/v1/outfit/generate', ({ respond }) => respond({ taskId: 'recover-task', status: 'PROCESSING' }));
  app.on('GET', '/v1/outfit/result/recover-task', ({ respond }) => ++polls === 1
    ? respond({ msg: 'temporary unavailable' }, 503)
    : respond({ taskId: 'recover-task', status: 'SUCCESS', outfits: [{ resultUrl: '/fixture-shirt.svg', items: [{ ...item, itemId: 9, isMain: true, color: '白色' }] }] }));
  await app.page.goto('/outfit-product.html?id=9');
  const submit = app.page.getByRole('button', { name: '立即生成', exact: true });
  await expect(submit).toBeEnabled();
  await submit.click();
  await expect(app.page.getByRole('img', { name: '换装效果图', exact: true })).toBeVisible();
  await expect(app.page.locator('.loading-overlay')).toHaveCount(0);
  await expect(app.page.getByRole('button', { name: '换一套', exact: true })).toBeEnabled();
  expect(polls).toBe(2);
  expect(app.requests.filter(r => r.path === '/v1/outfit/generate')).toHaveLength(1);
});

test('style generation keeps the draft across asynchronous failure and return to the form', async ({ app }) => {
  app.on('POST', '/v1/outfit/agent/recommend', ({ respond }) => respond({ taskId: 'style-task', status: 'PROCESSING' }));
  app.on('GET', '/v1/outfit/agent/result/style-task', ({ respond }) => respond({ taskId: 'style-task', status: 'FAILED', errorMsg: '测试风格生成失败' }));
  await app.page.goto('/outfit-agent.html');
  const scene = app.page.getByPlaceholder('如：下周面试 / 周末约会 / 闺蜜下午茶...');
  await scene.fill('日常可以穿出门');
  await app.page.locator('.btn-ai-outfit').click();
  await expect(app.page).toHaveURL(/outfit-result.html\?taskId=style-task/);
  await expect(app.page.getByText('测试风格生成失败', { exact: true })).toBeVisible();
  await expect(app.page.locator('.loading-overlay')).toHaveCount(0);
  await app.page.locator('a.btn-primary[href="/outfit-agent.html"]').click();
  await expect(scene).toHaveValue('日常可以穿出门');
  await expect(app.page.locator('.btn-ai-outfit')).toBeEnabled();
  await noOverflow(app.page);
});
test('checkout from an outfit confirms the current SKU quote before submitting the outfit context', async ({ app }) => {
  let quoteReads = 0;
  app.on('GET', '/skus/default-by-spu/9', ({ respond }) => {
    quoteReads++;
    return quoteReads === 1 ? respond({ msg: '报价服务暂不可用' }, 503)
      : respond({ id: 109, spuId: 9, price: 15900, stock: 2, status: 1 });
  });
  app.on('POST', '/orders', ({ respond }) => respond('9001'));
  const taskId = '550e8400-e29b-41d4-a716-446655440000';
  await app.context.addInitScript(id => {
    if (location.pathname !== '/order-confirm.html') return;
    localStorage.setItem('selectedCarts', JSON.stringify([{ itemId: 9, num: 1, name: '旧搭配报价', price: 100, stock: 999 }]));
    localStorage.setItem('pendingOutfitOrder', JSON.stringify({ taskId: id, outfitIndex: 0 }));
  }, taskId);
  await app.page.goto('/order-confirm.html');
  const checkout = app.page.getByRole('button', { name: '提交订单', exact: true });
  await expect(app.page.getByText('规格价格待确认', { exact: true })).toBeVisible();
  await expect(checkout).toBeDisabled();
  await app.page.getByRole('button', { name: '重试核对' }).click();
  await expect(app.page.getByText('库存 2', { exact: true })).toBeVisible();
  await expect(app.page.locator('.commerce-order-item')).toContainText('159.00');
  await checkout.click();
  await expect(app.page).toHaveURL(/pay.html\?id=9001/);
  const order = app.requests.find(request => request.method === 'POST' && request.path === '/orders');
  expect(order.body.details).toEqual([{ itemId: 9, skuId: 109, num: 1 }]);
  expect(order.body).toMatchObject({ outfitTaskId: taskId, outfitIndex: 0 });
  expect(quoteReads).toBe(2);
});
