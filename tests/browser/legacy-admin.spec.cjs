const { test, expect, noOverflow } = require('./fixtures.cjs');

test('legacy platform login rejects merchant role and keeps the session empty', async ({ app }) => {
  app.on('POST', '/users/login', async ({ route }) => route.fulfill({
    contentType: 'application/json', body: JSON.stringify({ id: 2, username: 'merchant', role: 2, token: 'merchant-token' })
  }));
  await app.page.goto('/legacy-admin/login.html');
  await app.page.getByLabel('用户名').fill('merchant');
  await app.page.getByLabel('密码').fill('password');
  await app.page.getByRole('button', { name: '登录' }).click();
  await expect(app.page.getByRole('alert')).toContainText('没有平台管理员权限');
  expect(await app.page.evaluate(() => sessionStorage.getItem('zmall-platform-token'))).toBeNull();
});

test('legacy user page uses platform JWT and status values from the real API contract', async ({ app }) => {
  app.on('GET', '/users/admin/page', async ({ route }) => route.fulfill({
    contentType: 'application/json', body: JSON.stringify({
      list: [{ id: 31, username: 'consumer-31', phone: '13800000031', role: 1, status: 0, createTime: '2026-11-08 09:30:00' }],
      total: 1, pages: 1
    })
  }));
  await app.context.addInitScript(() => sessionStorage.setItem('zmall-platform-token', 'signed-platform-fixture'));
  await app.page.goto('/legacy-admin/users.html');
  await expect(app.page.getByRole('heading', { name: '用户管理' })).toBeVisible();
  await expect(app.page.getByText('consumer-31')).toBeVisible();
  await expect(app.page.getByText('冻结', { exact: true })).toBeVisible();
  const request = app.requests.find(call => call.path === '/users/admin/page');
  expect(request.headers.authorization).toBe('Bearer signed-platform-fixture');
  expect(request.headers.authorization).not.toBe('admin');
});

test('legacy user erase is limited to frozen consumers and confirms audit anonymization', async ({ app }) => {
  const users = [
    { id: 31, username: 'frozen-consumer', phone: '13800000031', role: 1, status: 0, createTime: '2026-11-08 09:30:00' },
    { id: 32, username: 'active-consumer', phone: '13800000032', role: 1, status: 1, createTime: '2026-11-08 09:31:00' },
    { id: 33, username: 'merchant-admin', phone: '13800000033', role: 2, status: 0, createTime: '2026-11-08 09:32:00' }
  ];
  app.on('GET', '/users/admin/page', ({ respond }) => respond({ list: users, total: users.length, pages: 1 }));
  app.on('DELETE', '/users/admin/31', ({ respond }) => {
    users.splice(0, 1);
    return respond({ success: true });
  });
  await app.context.addInitScript(() => sessionStorage.setItem('zmall-platform-token', 'signed-platform-fixture'));
  await app.page.goto('/legacy-admin/users.html');

  const rows = app.page.locator('.el-table__body-wrapper tbody tr');
  const frozenRow = rows.filter({ hasText: 'frozen-consumer' });
  const activeRow = rows.filter({ hasText: 'active-consumer' });
  const merchantRow = rows.filter({ hasText: 'merchant-admin' });
  await expect(frozenRow).toBeVisible();
  await expect(activeRow.getByRole('button', { name: '永久删除用户' })).toBeDisabled();
  await expect(merchantRow.getByRole('button', { name: '永久删除用户' })).toHaveCount(0);

  await frozenRow.getByRole('button', { name: '永久删除用户' }).click();
  const confirmation = app.page.locator('.el-message-box');
  await expect(confirmation).toContainText('订单、支付和资金流水会保留并匿名化');
  await app.page.getByRole('button', { name: '确定', exact: true }).click();
  await expect(frozenRow).toHaveCount(0);

  const deletion = app.requests.find(call => call.method === 'DELETE' && call.path === '/users/admin/31');
  expect(deletion.headers.authorization).toBe('Bearer signed-platform-fixture');
  await noOverflow(app.page);
});
