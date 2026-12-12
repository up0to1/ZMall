const { test, expect } = require('./fixtures.cjs');

test('platform resolves a dispute and reloads its audit event', async ({ app }) => {
  await app.context.addInitScript(() => sessionStorage.setItem('zmall-platform-token', 'isolated-platform'));
  const path = '/orders/admin/support';
  const dispute = {id: '21', orderId: '2124423750555217922', kind: 'delivery', status: 'OPEN',
    description: '物流长时间无更新', evidence: '运单 SF-DEMO'};
  app.on('GET', path, ({ call, respond }) => {
    expect(call.headers.authorization).toBe('Bearer isolated-platform');
    return respond({disputes: [dispute], events: dispute.resolution
      ? [{orderId: dispute.orderId, packageId: 101, actorType: 'PLATFORM', action: 'dispute-close'}] : []});
  });
  app.on('PUT', path + '/21', ({ call, respond }) => {
    dispute.status = 'CLOSED';
    dispute.resolution = call.body.resolution;
    return respond(null);
  });
  await app.page.goto('/legacy-admin/order-support.html');
  await expect(app.page.getByText('物流长时间无更新')).toBeVisible();
  await app.page.getByLabel('处理意见').fill('已联系商家核对物流');
  await app.page.getByRole('button', {name: '记录并结案'}).click();
  await expect(app.page.getByText('已联系商家核对物流')).toBeVisible();
  await expect(app.page.getByRole('cell', {name: '处理申诉'})).toBeVisible();
});
