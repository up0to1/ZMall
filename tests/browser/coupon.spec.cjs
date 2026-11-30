const { test, expect, deferred, noOverflow } = require('./fixtures.cjs');

test('an uncertain free coupon claim stays locked until the received count is reconciled', async ({ app }) => {
  const claimResponse = deferred();
  const coupon = {
    id: 77,
    name: '联调测试优惠券',
    couponType: 1,
    type: 1,
    typeText: '满减券',
    discountValue: 500,
    thresholdAmount: 0,
    purchasePrice: 0,
    perUserLimit: 1,
    validDays: 30,
    totalCount: 50,
    receivedCount: 0
  };
  let countReads = 0;
  let claimCalls = 0;
  const dialogMessages = [];

  app.page.on('dialog', async dialog => {
    dialogMessages.push(dialog.message());
    await dialog.accept();
  });
  app.on('GET', '/coupons/available', ({ respond }) => respond({ list: [coupon], total: 1, pages: 1 }));
  app.on('GET', '/coupons/user/received-count', ({ respond }) => {
    countReads += 1;
    return respond({ 77: countReads > 1 ? 1 : 0 });
  });
  app.on('POST', '/coupons/77/receive', async ({ respond }) => {
    claimCalls += 1;
    await claimResponse.promise;
    // Model a lost/failed response after the server may already have committed the claim.
    return respond({ msg: 'gateway timeout after commit' }, 503);
  });

  await app.page.goto('/coupon-center.html');
  await expect.poll(() => app.requests.filter(request => request.path === '/coupons/available').length, {
    message: () => JSON.stringify(app.requests.map(request => request.method + ' ' + request.path))
  }).toBe(1);
  const claimButton = app.page.locator('.coupon-card .action-btn');
  await expect(claimButton).toBeEnabled();
  await claimButton.evaluate(button => { button.click(); button.click(); });

  await expect(claimButton).toHaveText('领取中…');
  await expect(claimButton).toBeDisabled();
  await expect.poll(() => claimCalls).toBe(1);
  claimResponse.resolve();

  await expect.poll(() => countReads).toBe(2);
  await expect(app.page.getByRole('button', { name: '已领取', exact: true })).toBeDisabled();
  expect(app.requests.filter(request => request.path === '/coupons/77/receive' && request.method === 'POST')).toHaveLength(1);
  expect(countReads).toBe(2);
  expect(dialogMessages.some(message => message.includes('暂无法确认'))).toBe(true);
  await noOverflow(app.page);
});

test('an uncertain paid coupon order survives reload and needs order review before retry', async ({ app }) => {
  const orderResponse = deferred();
  const coupon = {
    id: 78,
    name: '联调付费优惠券',
    couponType: 1,
    type: 1,
    typeText: '满减券',
    discountValue: 2000,
    thresholdAmount: 5000,
    purchasePrice: 1000,
    perUserLimit: 2,
    validDays: 30,
    totalCount: 50,
    receivedCount: 0
  };
  const dialogMessages = [];
  let purchaseCalls = 0;
  app.page.on('dialog', async dialog => {
    dialogMessages.push(dialog.message());
    await dialog.accept();
  });
  app.on('GET', '/coupons/available', ({ respond }) => respond({ list: [coupon], total: 1, pages: 1 }));
  app.on('POST', '/coupons/78/purchase', async ({ respond }) => {
    purchaseCalls += 1;
    await orderResponse.promise;
    // The order may have been committed even though the browser received an error.
    return respond({ msg: 'gateway timeout after order creation' }, 503);
  });

  await app.page.goto('/coupon-center.html');
  const card = app.page.locator('.coupon-card');
  await card.getByRole('button', { name: '购买', exact: true }).click();
  const confirmPurchase = app.page.locator('.modal-actions .btn-confirm');
  await confirmPurchase.evaluate(button => { button.click(); button.click(); });
  await expect(confirmPurchase).toHaveText('正在创建订单…');
  await expect(confirmPurchase).toBeDisabled();
  await expect.poll(() => purchaseCalls).toBe(1);
  expect(dialogMessages.filter(message => message.startsWith('确认花费'))).toHaveLength(1);

  orderResponse.resolve();
  await expect(app.page.getByRole('alert')).toContainText('我的订单');
  await expect(card.getByRole('button', { name: '待核对订单', exact: true })).toBeVisible();
  expect(dialogMessages.some(message => message.includes('结果暂无法确认'))).toBe(true);
  expect(app.requests.filter(request => request.path === '/coupons/78/purchase' && request.method === 'POST')).toHaveLength(1);

  await app.page.reload();
  const reloadedCard = app.page.locator('.coupon-card');
  const reviewButton = reloadedCard.getByRole('button', { name: '待核对订单', exact: true });
  await expect(reviewButton).toBeVisible();
  await reviewButton.click();
  await expect(app.page.getByRole('alert')).toContainText('请先到');
  const releaseGuard = app.page.getByRole('button', { name: '我已核对订单，可以重新购买', exact: true });
  await releaseGuard.click();
  await expect(app.page.getByRole('button', { name: '确认购买', exact: true })).toBeEnabled();
  expect(app.requests.filter(request => request.path === '/coupons/78/purchase' && request.method === 'POST')).toHaveLength(1);
  await noOverflow(app.page);
});
