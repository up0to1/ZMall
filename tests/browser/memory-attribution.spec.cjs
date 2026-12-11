const { test, expect, item, noOverflow } = require('./fixtures.cjs');

test('each inferred preference has its own evidence counts', async ({ app }) => {
  app.on('GET', '/v1/outfit/agent/memory-settings', ({ respond }) => respond({
    enabled: true, preferences: [], episodes: [], corrections: [],
    behavior: {
      signal_count: 4, signal_types: ['ITEM_VIEW', 'CART_ADD', 'ORDER_PLACE'],
      top_colors: ['黑色', '白色'], top_styles: ['通勤'], top_categories: ['上衣'],
      price_distribution: { min: 1000, median: 3000, max: 5000 },
      sources: {
        color: { 黑色: { ITEM_VIEW: 2, CART_ADD: 1 }, 白色: { ORDER_PLACE: 1 } },
        style: { 通勤: { CART_ADD: 1 } }, category: { 上衣: { ITEM_VIEW: 2 } },
        price: { all: { ITEM_VIEW: 2, ORDER_PLACE: 1 } },
      },
    },
  }));
  await app.page.goto('/memory-settings.html');
  const rows = app.page.locator('.inference-row');
  await expect(rows.filter({ hasText: '黑色' }).locator('.small')).toHaveText('浏览 2 条 · 加购 1 条');
  await expect(rows.filter({ hasText: '白色' }).locator('.small')).toHaveText('下单 1 条');
  await expect(rows.filter({ hasText: '通勤' }).locator('.small')).toHaveText('加购 1 条');
  await expect(rows.filter({ hasText: '上衣' }).locator('.small')).toHaveText('浏览 2 条');
  await expect(rows.filter({ hasText: '中位数' })).toContainText('浏览 2 条 · 下单 1 条');
  await noOverflow(app.page);
});

test('outfit explanations distinguish saved likes from matching history and support old results', async ({ app }) => {
  const taskId = '550e8400-e29b-41d4-a716-446655441173';
  const outfit = { resultUrl: '/fixture-shirt.svg', items: [{ ...item, itemId: 9 }] };
  const previous = { keptCategories: [], inventoryStatus: 'verified' };
  app.on('GET', '/body-profile', ({ respond }) => respond([]));
  app.on('GET', '/v1/outfit/agent/memory/' + taskId, ({ respond }) => respond({ memorySyncStatus: 'synced' }));
  app.on('GET', '/v1/outfit/agent/result/' + taskId, ({ respond }) => respond({
    taskId, status: 'SUCCESS', stage: 'vton', outfits: [
      { ...outfit, recommendationExplanation: {
        ...previous, preferenceMatches: ['上衣 · 黑色'], behaviorMatches: ['上衣 · 通勤（同风格记录：加购 1 条）'],
      } },
      { ...outfit, recommendationExplanation: previous },
    ],
  }));
  await app.page.goto('/outfit-result.html?taskId=' + taskId);
  const summaries = app.page.getByText('推荐依据', { exact: true });
  await expect(summaries).toHaveCount(2);
  await summaries.first().click();
  await summaries.last().click();
  await expect(app.page.getByText('符合主动偏好：上衣 · 黑色')).toBeVisible();
  await expect(app.page.getByText('上衣 · 通勤（同风格记录：加购 1 条）')).toBeVisible();
  await expect(app.page.getByText('与历史行为相符')).toHaveCount(1);
  await noOverflow(app.page);
});
