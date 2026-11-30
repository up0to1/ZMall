const { test, expect } = require('./fixtures.cjs');

test('wallet recharge reuses its idempotency key after an ambiguous failure', async ({ app }) => {
  const { page, requests } = app;
  const rechargeAttempts = [];

  app.on('GET', '/users/me', ({ respond }) => respond({
    id: 20,
    userId: 20,
    username: '测试账户',
    phone: '13800138000',
    role: 1,
    balance: 0
  }));
  app.on('GET', '/favorites', ({ respond }) => respond([]));
  app.on('POST', '/users/recharge', ({ call, respond }) => {
    rechargeAttempts.push(call.body);
    if (rechargeAttempts.length === 1) return respond({ msg: '充值服务暂不可用' }, 503);
    return respond({ msg: '充值成功' });
  });

  await page.goto('/profile.html');
  await expect(page.locator('#recharge-amount')).toBeVisible();
  await page.locator('#recharge-amount').fill('37');
  await page.getByRole('button', { name: '立即充值' }).click();
  await expect(page.locator('#account-wallet .msg[role="status"]')).toHaveText('充值服务暂不可用');
  expect(rechargeAttempts).toHaveLength(1);

  await page.locator('#recharge-amount').fill('50');
  await page.getByRole('button', { name: '立即充值' }).click();
  await expect(page.locator('#account-wallet .msg[role="status"]')).toHaveText('上次充值结果尚未确认，已恢复原金额；请按原金额重试以避免重复充值');
  await expect(page.locator('#recharge-amount')).toHaveValue('37');
  expect(rechargeAttempts).toHaveLength(1);

  await page.getByRole('button', { name: '立即充值' }).click();
  await expect(page.locator('#account-wallet .msg[role="status"]')).toHaveText('充值成功！');
  expect(rechargeAttempts).toHaveLength(2);
  expect(rechargeAttempts[0]).toEqual({ amount: 3700, rechargeKey: expect.any(String) });
  expect(rechargeAttempts[1]).toEqual(rechargeAttempts[0]);
  expect(requests.filter(request => request.path === '/users/me' && request.method === 'GET').length).toBeGreaterThanOrEqual(2);
});
