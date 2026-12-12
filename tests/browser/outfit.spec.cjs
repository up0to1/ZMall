const { test, expect, item, deferred, noOverflow } = require('./fixtures.cjs');
const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jEAAAAABJRU5ErkJggg==', 'base64');

test('accepted cart stays pending across reload and retries without generation', async ({ app }) => {
  const taskId = '550e8400-e29b-41d4-a716-446655440003';
  const attempts = [];
  app.on('GET', '/v1/outfit/agent/memory/' + taskId, ({ respond }) => respond({ memorySyncStatus: 'synced' }));
  app.on('GET', '/v1/outfit/agent/result/' + taskId, ({ respond }) => respond({
    taskId, status: 'SUCCESS', accepted: true, acceptedAction: 'cart', outfitIndex: 1, cartSyncStatus: 'pending',
  }));
  app.on('POST', '/v1/outfit/agent/accept', ({ call, respond }) => {
    attempts.push(call.body);
    return attempts.length === 1 ? respond({ detail: '购物车暂不可用' }, 503)
      : respond({ taskId, status: 'ACCEPTED', accepted: true, outfitIndex: 1, acceptedAction: 'cart', cartSyncStatus: 'synced' });
  });
  await app.page.goto('/outfit-result.html?taskId=' + taskId);
  await expect(app.page.getByRole('heading', { name: '已采纳，购物车待同步' })).toBeVisible();
  await app.page.reload();
  const retry = app.page.getByRole('button', { name: '重试加购', exact: true });
  await expect(retry).toBeVisible();
  await expect(app.page.getByRole('link', { name: '查看购物车', exact: true })).toHaveCount(0);
  await retry.click();
  await expect(app.page.getByRole('alert')).toHaveText('购物车同步暂未完成，请稍后重试。');
  await expect(app.page.getByRole('heading', { name: '已采纳，购物车待同步' })).toBeVisible();
  await retry.click();
  await expect(app.page.getByRole('heading', { name: '已采纳并加入购物车' })).toBeVisible();
  await expect(app.page.getByRole('link', { name: '查看购物车', exact: true })).toBeVisible();
  await expect(retry).toHaveCount(0);
  expect(attempts).toEqual([
    { taskId, outfitIndex: 1, acceptedAction: 'cart' },
    { taskId, outfitIndex: 1, acceptedAction: 'cart' },
  ]);
  expect(app.requests.filter(r => r.method === 'POST' && /generate|feedback/.test(r.path))).toHaveLength(0);
  await noOverflow(app.page);
});

test('legacy accepted carts without synchronization metadata keep their cart link', async ({ app }) => {
  const taskId = '550e8400-e29b-41d4-a716-446655440004';
  app.on('GET', '/v1/outfit/agent/memory/' + taskId, ({ respond }) => respond({ memorySyncStatus: 'synced' }));
  app.on('GET', '/v1/outfit/agent/result/' + taskId, ({ respond }) => respond({
    taskId, status: 'SUCCESS', accepted: true, acceptedAction: 'cart', outfitIndex: 0,
  }));
  await app.page.goto('/outfit-result.html?taskId=' + taskId);
  await expect(app.page.getByRole('link', { name: '查看购物车', exact: true })).toBeVisible();
  await expect(app.page.getByRole('button', { name: '重试加购', exact: true })).toHaveCount(0);
});

test('adding an unmarked outfit uses acceptance once and recovers pending cart after HTTP failure', async ({ app }) => {
  const taskId = '550e8400-e29b-41d4-a716-446655440005';
  let accepted = false;
  app.on('GET', '/body-profile', ({ respond }) => respond([]));
  app.on('GET', '/v1/outfit/agent/memory/' + taskId, ({ respond }) => respond({ memorySyncStatus: 'synced' }));
  app.on('GET', '/v1/outfit/agent/result/' + taskId, ({ respond }) => respond({
    taskId, status: 'SUCCESS', accepted, acceptedAction: accepted ? 'cart' : '',
    outfitIndex: 0, cartSyncStatus: accepted ? 'pending' : undefined,
    outfits: [{ resultUrl: '/fixture-shirt.svg', items: [{ ...item, itemId: 9 }] }],
  }));
  app.on('POST', '/v1/outfit/agent/accept', ({ respond }) => {
    accepted = true;
    return respond({ detail: '购物车待同步' }, 503);
  });
  app.page.on('dialog', dialog => dialog.accept());
  await app.page.goto('/outfit-result.html?taskId=' + taskId);
  await app.page.getByRole('radio').check();
  await app.page.getByRole('button', { name: '加购整套', exact: true }).click();
  await expect(app.page.getByRole('heading', { name: '已采纳，购物车待同步' })).toBeVisible();
  await expect(app.page.getByRole('button', { name: '重试加购', exact: true })).toBeVisible();
  await expect(app.page.getByRole('link', { name: '查看订单', exact: true })).toHaveCount(0);
  const writes = app.requests.filter(r => r.method === 'POST');
  expect(writes.map(r => r.path)).toEqual(['/v1/outfit/agent/accept']);
  expect(writes[0].body).toMatchObject({ taskId, outfitIndex: 0, acceptedAction: 'cart' });
});

test('incomplete try-on explains retry and keeps original product details available', async ({ app }) => {
  const taskId = '550e8400-e29b-41d4-a716-446655440002';
  app.on('GET', '/v1/outfit/agent/result/' + taskId, ({ respond }) => respond({
    taskId,
    status: 'SUCCESS',
    stage: 'vton',
    outfits: [{ resultUrl: null, isPartialFailure: true, items: [{ ...item, itemId: 9 }] }],
  }));
  await app.page.goto('/outfit-result.html?taskId=' + taskId);
  await expect(app.page.getByText('这套试穿未完整生成，可重新搭配，也可查看原商品后选购。', { exact: true })).toBeVisible();
  await expect(app.page.getByText('该套生成失败', { exact: true })).toBeVisible();
  await expect(app.page.locator('.vton-image')).toHaveCount(0);
  await expect(app.page.getByRole('link', { name: '查看商品', exact: true })).toBeVisible();
  await noOverflow(app.page);
});

test('a try-on with only a private wardrobe garment has no catalog purchase link', async ({ app }) => {
  const taskId = '550e8400-e29b-41d4-a716-446655440019';
  app.on('GET', '/v1/outfit/agent/result/' + taskId, ({ respond }) => respond({
    taskId, status: 'SUCCESS', stage: 'vton',
    outfits: [{resultUrl: '/fixture-shirt.svg', items: [
      {itemId: -3, name: '自有衣物 · 上衣', category: '上衣', source: 'wardrobe', isWardrobePicked: true, price: 0},
    ]}],
  }));
  await app.page.goto('/outfit-result.html?taskId=' + taskId);
  await expect(app.page.getByText(/自有衣物 · 上衣/).first()).toBeVisible();
  await app.page.getByRole('radio', {name: '选择此套'}).check();
  await expect(app.page.getByText('本套使用自有衣物，无需购买。')).toBeVisible();
  await expect(app.page.getByRole('link', {name: '查看商品', exact: true})).toHaveCount(0);
  await expect(app.page.getByRole('button', {name: '加购整套', exact: true})).toBeDisabled();
});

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

for (const mode of ['agent', 'product']) {
  for (const retryInitiallyFails of [false, true]) {
    test(`${mode}: preference save failure recovers${retryInitiallyFails ? ' after a failed retry request' : ' through retry'}`, async ({ app }) => {
      const taskId = '550e8400-e29b-41d4-a716-446655440010';
      const operationId = '550e8400-e29b-41d4-a716-446655440011';
      const preferencePath = '/v1/outfit/agent/preference-memory';
      let attempts = 0;
      let retryQueued = false;
      const receipt = status => ({ operationId, createdAt: '2026-12-07T12:00:00',
        fields: ['preferred_price_range'], memorySyncStatus: status });
      app.on('GET', preferencePath, ({ respond }) => respond({
        items: [receipt(retryQueued ? 'synced' : 'failed')], nextOffset: null,
      }));
      app.on('POST', preferencePath + '/' + operationId + '/retry', ({ respond }) => {
        attempts++;
        if (retryInitiallyFails && attempts === 1) return respond({ detail: '同步服务暂不可用' }, 503);
        retryQueued = true;
        return respond(receipt('pending'));
      });
      await app.page.routeWebSocket('**/ws/ai/**', ws => ws.close());
      const base = mode === 'agent' ? '/v1/outfit/agent' : '/v1/outfit';
      app.on('GET', base + '/result/' + taskId, ({ respond }) => respond({
        taskId, status: 'SUCCESS', accepted: false,
        outfits: [{ resultUrl: '/fixture-shirt.svg', items: [{ ...item, itemId: 9, isMain: true }] }],
      }));
      if (mode === 'agent') {
        await app.page.goto('/outfit-result.html?taskId=' + taskId);
      } else {
        app.on('POST', base + '/generate', ({ respond }) => respond({ taskId, status: 'PROCESSING' }));
        await app.page.goto('/outfit-product.html?id=9');
        await app.page.getByRole('button', { name: '立即生成', exact: true }).click();
      }
      await expect(app.page.getByText(/预算长期保存失败/)).toBeVisible();
      const retry = app.page.getByRole('button', { name: '重试保存', exact: true });
      await retry.click();
      if (retryInitiallyFails) {
        await expect(app.page.getByText(/暂时无法读取偏好保存状态/)).toBeVisible();
        await expect(app.page.getByText(/预算长期保存失败/)).toBeVisible();
        await retry.click();
      }
      await expect(app.page.getByText('1 项长期偏好待同步。', { exact: true })).toBeVisible();
      await expect(app.page.getByText('最近的长期偏好已保存', { exact: true })).toBeVisible();
      await expect(retry).toHaveCount(0);
      expect(attempts).toBe(retryInitiallyFails ? 2 : 1);
      expect(app.requests.filter(request => request.method === 'POST' && /feedback|accept/.test(request.path))).toHaveLength(0);
      await noOverflow(app.page);
    });
  }
}

for (const url of ['/outfit-product.html?id=9', '/outfit-agent.html']) {
  test(`${url}: invalid uploads do not send requests and a 413 can be recovered by retry`, async ({ app }) => {
    const gate = deferred();
    let upload = 0;
    app.on('POST', '/v1/outfit/photo', async ({ respond }) => {
      if (++upload === 1) { await gate.promise; return respond({ detail: '照片编码后超过服务限制' }, 413); }
      return respond({ photoSessionKey: '20:0123456789abcdef0123456789abcdef' });
    });
    await app.page.goto(url);
    await app.page.getByRole('button', { name: /上传我的真人照片/ }).click();
    const input = app.page.locator('input[type=file]');
    const consent = app.page.getByRole('checkbox', { name: /我同意上传本次选择的照片/ });
    await expect(consent).not.toBeChecked();
    await expect(app.page.locator('.photo-uploader')).toBeDisabled();
    await input.setInputFiles({ name: 'no-consent.png', mimeType: 'image/png', buffer: png });
    await expect(app.page.locator('.photo-uploader img')).toHaveCount(0);
    expect(upload).toBe(0);
    await consent.check();
    await input.dispatchEvent('cancel');
    await expect(consent).not.toBeChecked();
    await consent.check();
    await input.setInputFiles({ name: 'invalid.gif', mimeType: 'image/gif', buffer: Buffer.from('GIF89a') });
    await expect(app.page.locator('.photo-error')).toContainText('仅支持 JPG/PNG');
    expect(upload).toBe(0);
    await consent.check();
    await input.setInputFiles({ name: 'large.jpg', mimeType: 'image/jpeg', buffer: Buffer.alloc(10485761) });
    await expect(app.page.locator('.photo-error')).toContainText('图片不能超过 10MB');
    expect(upload).toBe(0);
    await consent.check();
    await input.setInputFiles({ name: 'photo.png', mimeType: 'image/png', buffer: png });
    await expect(consent).not.toBeChecked();
    await expect(app.page.locator('.photo-status')).toBeVisible();
    await expect(app.page.locator('.btn-ai-outfit').first()).toBeDisabled();
    gate.resolve();
    await expect(app.page.locator('.photo-error')).toContainText('照片编码后超过服务限制');
    await expect(app.page.locator('.photo-status')).toHaveCount(0);
    await expect(app.page.locator('.photo-uploader img')).toBeVisible();
    await app.page.getByRole('button', { name: '重试上传', exact: true }).click();
    await expect(app.page.getByRole('button', { name: '清除照片', exact: true })).toBeVisible();
    await expect(app.page.locator('.photo-error')).toHaveCount(0);
    expect(upload).toBe(2);
    expect(app.requests.filter(r => r.path === '/v1/outfit/photo').map(r => r.body.consent)).toEqual([true, true]);
    await expect(app.page.getByRole('button', { name: '更换照片' })).toBeDisabled();
    expect(await app.page.evaluate(() => JSON.parse(sessionStorage.getItem('outfit_photo_session')).key)).toBe('20:0123456789abcdef0123456789abcdef');
    expect(await app.page.evaluate(() => localStorage.getItem('outfit_photo_session'))).toBeNull();
    let clears = 0;
    app.on('DELETE', '/v1/outfit/photo', ({ respond }) => ++clears === 1 ? respond({ detail: '暂不可用' }, 503) : respond({ msg: '已清除' }));
    await consent.check();
    await app.page.getByRole('button', { name: '清除照片', exact: true }).click();
    await expect(consent).not.toBeChecked();
    await expect(app.page.getByRole('button', { name: '重试清除', exact: true })).toBeVisible();
    await expect(app.page.locator('.photo-uploader img')).toBeVisible();
    await app.page.getByRole('button', { name: '重试清除', exact: true }).click();
    await expect(app.page.locator('.photo-uploader img')).toHaveCount(0);
    expect(await app.page.evaluate(() => sessionStorage.getItem('outfit_photo_session'))).toBeNull();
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
