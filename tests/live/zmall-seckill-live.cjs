// Exercises the merchant-to-consumer seckill flow against the disposable Docker stack.
const assert = require('node:assert/strict');
const { execFileSync } = require('node:child_process');
const { randomBytes } = require('node:crypto');
const { chromium, expect, request } = require('@playwright/test');

const portal = 'http://127.0.0.1:28080';
const workbench = 'http://127.0.0.1:28082';
const paidMode = process.env.ZMALL_SECKILL_LIVE_PAYMENT === '1';
const timeoutMode = process.env.ZMALL_SECKILL_LIVE_TIMEOUT === '1';
const paidCoupon = paidMode || timeoutMode;
const itemId = paidCoupon ? 900000003 : 900000002;
const buyerId = 900000001;
const sellerId = 900000002;
const nonce = randomBytes(7).toString('hex');
const outsiderName = 'sec_' + nonce;
const couponName = 'seckill_e2e_' + nonce;

function docker(args) {
  return execFileSync('docker', args, { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] }).trim();
}

function assertLab() {
  const [nginx, mysql, trade] = JSON.parse(docker(['inspect', 'zmall-test-full-nginx-1',
    'zmall-test-full-mysql-1', 'zmall-test-full-trade-service-1']));
  for (const service of [nginx, mysql, trade]) {
    assert.ok(service.State.Running && service.Config.Labels['com.docker.compose.project'] === 'zmall-test'
      && service.Config.Labels['com.zmall.deploy.role'] === 'full');
  }
  assert.ok(mysql.Mounts.some(mount => mount.Destination === '/var/lib/mysql' && mount.Name === 'zmall-test_full-mysql-data'));
  for (const [internal, external] of [['18080/tcp', '28080'], ['18082/tcp', '28082']]) {
    assert.ok(nginx.NetworkSettings.Ports[internal]?.some(port => port.HostIp === '127.0.0.1' && port.HostPort === external));
  }
}

function sql(database, statement) {
  return docker(['exec', 'zmall-test-full-mysql-1', 'sh', '-lc',
    'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --protocol=TCP -uroot -N -B "$1" -e "$2"', 'fixture', database, statement]);
}

function redis(...args) {
  return docker(['exec', 'zmall-test-full-redis-1', 'sh', '-lc',
    'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli "$@"', 'fixture', ...args]);
}

async function login(api, origin, username, password, role) {
  assert.ok(password, 'Provide a synthetic account password');
  const response = await api.post(origin + '/api/users/login', { data: { username, password } });
  assert.ok(response.ok(), `Synthetic account login returned HTTP ${response.status()}`);
  const user = await response.json();
  assert.ok(user.token);
  assert.equal(Number(user.role), role);
  return user;
}

async function run() {
  assert.equal(process.env.ZMALL_SECKILL_LIVE_WRITE, '1', 'Enable the isolated seckill acceptance explicitly');
  assert.ok(!timeoutMode || !paidMode, 'Run the timeout and payment checks separately');
  assertLab();
  const api = await request.newContext({ timeout: 10000 });
  const seller = await login(api, workbench, 'demo_merchant', process.env.ZMALL_TEST_DEMO_MERCHANT_PASSWORD, 2);
  const buyer = await login(api, portal, 'demo_buyer', process.env.ZMALL_TEST_DEMO_BUYER_PASSWORD, 1);
  assert.equal(Number(seller.userId), sellerId);
  assert.equal(Number(buyer.userId), buyerId);
  const sellerHeaders = { Authorization: 'Bearer ' + seller.token };
  const buyerHeaders = { Authorization: 'Bearer ' + buyer.token };
  const fixture = sql('hm-item', `SELECT stock FROM item WHERE id=${itemId} AND item_type=1 AND creater=${sellerId} AND brand='ZMall Demo'`);
  assert.match(fixture, /^\d+$/, 'Expected the normal synthetic demo product');
  const stockBefore = Number(fixture);
  assert.ok(stockBefore >= 3);
  const balance = () => Number(sql('hm-user', `SELECT balance FROM user WHERE id=${buyerId}`));
  if (paidMode) assert.ok(balance() >= 3100, 'The synthetic wallet needs at least 31 yuan');
  const activeOrder = () => sql('hm-trade', 'SELECT o.id FROM `order` o JOIN order_detail d ON d.order_id=o.id'
    + ` WHERE o.user_id=${buyerId} AND o.order_type=3 AND o.status=1 AND d.item_id=${itemId}`);
  assert.equal(activeOrder(), '', 'Existing unpaid seckill order would interfere with this fixture');

  const send = async (method, path, headers, data, origin = workbench) => {
    const response = await api.fetch(origin + path, { method, headers, data });
    assert.ok(response.ok(), `${method} ${path} returned HTTP ${response.status()}`);
    return response;
  };
  const batch = async (kind, id, headers) =>
    (await send('POST', `/api/seckill/admin/${kind}/preheat/batch`, headers, [id])).json();

  let couponId;
  let itemAttempted = false;
  let browser;
  try {
    await send('POST', '/api/coupons/admin', sellerHeaders, { name: couponName, type: 1, discountValue: 300,
      thresholdAmount: 0, purchasePrice: paidCoupon ? 100 : 0, totalCount: 10, perUserLimit: 1, couponType: 1, status: 1, scopeType: 1, validDays: 7 });
    couponId = sql('hm-trade', `SELECT id FROM coupon WHERE name='${couponName}' AND creater=${sellerId}`);
    assert.match(couponId, /^\d+$/);
    const [rushBeginTime, rushEndTime] = sql('hm-trade',
      "SELECT DATE_FORMAT(UTC_TIMESTAMP()+INTERVAL 490 MINUTE,'%Y-%m-%d %H:%i:%s'),"
      + "DATE_FORMAT(UTC_TIMESTAMP()+INTERVAL 9 HOUR,'%Y-%m-%d %H:%i:%s')").split('\t');
    const window = { rushBeginTime, rushEndTime, seckillStock: 3, maxPerUser: 1 };
    itemAttempted = true;
    const itemConfig = await send('POST', '/api/seckill/admin/item/batch', sellerHeaders, { ...window, itemIds: [itemId], seckillPrice: 3000 });
    assert.equal(await itemConfig.json(), 1);
    const couponConfig = await send('POST', '/api/seckill/admin/coupon/batch', sellerHeaders, { ...window, couponIds: [couponId] });
    assert.equal(await couponConfig.json(), 1);

    if (!paidCoupon) {
      const outsiderPassword = 'P-' + randomBytes(9).toString('hex');
      await send('POST', '/api/users/register', {}, { username: outsiderName, password: outsiderPassword });
      assert.equal(sql('hm-user', `UPDATE user SET role=2 WHERE username='${outsiderName}' AND role=1; SELECT ROW_COUNT()`), '1');
      const outsider = await login(api, workbench, outsiderName, outsiderPassword, 2);
      const outsiderHeaders = { Authorization: 'Bearer ' + outsider.token };
      assert.equal(await batch('item', itemId, outsiderHeaders), 0);
      assert.equal(await batch('coupon', couponId, outsiderHeaders), 0);
      for (const [kind, key, id] of [['item', 'itemId', itemId], ['coupon', 'couponId', couponId]]) {
        const response = await send('GET', `/api/seckill/admin/${kind}/list`, sellerHeaders);
        const activity = (await response.json()).find(record => String(record[key]) === String(id));
        assert.equal(activity?.preheatStatus, 0);
      }
      console.log('seckill-cross-merchant PASS (other shop could warm up neither activity)');
    }

    // Advance only the synthetic activity's start time. This avoids waiting for the normal five-minute lead time.
    const startedAt = 'UTC_TIMESTAMP()+INTERVAL 8 HOUR-INTERVAL 1 MINUTE';
    assert.equal(sql('hm-trade', `UPDATE seckill_item SET rush_begin_time=${startedAt} WHERE item_id=${itemId}; SELECT ROW_COUNT()`), '1');
    assert.equal(sql('hm-trade', `UPDATE seckill_coupon SET rush_begin_time=${startedAt} WHERE coupon_id=${couponId}; SELECT ROW_COUNT()`), '1');
    assert.equal(await batch('item', itemId, sellerHeaders), 1);
    assert.equal(await batch('coupon', couponId, sellerHeaders), 1);
    if (!paidCoupon) {
      const couponVisible = async (path, headers, origin) => {
        const response = await send('GET', path, headers, undefined, origin);
        return (await response.json()).some(row => String(row.couponId) === couponId);
      };
      await send('PUT', `/api/coupons/admin/${couponId}/status/0`, sellerHeaders);
      assert.equal(await couponVisible('/api/seckill/coupons', buyerHeaders, portal), false);
      assert.equal(await couponVisible('/api/seckill/admin/coupon/list', sellerHeaders, workbench), true);
      const rejected = await send('POST', `/api/seckill/coupon/${couponId}`, buyerHeaders, undefined, portal);
      assert.equal((await rejected.json()).code, 1);
      await send('PUT', `/api/coupons/admin/${couponId}/status/1`, sellerHeaders);
      assert.equal(await couponVisible('/api/seckill/coupons', buyerHeaders, portal), true);
      console.log('seckill-coupon-visibility PASS (delisted coupon is hidden and cannot be claimed, relisting restores it)');
    }

    const executablePath = process.env.PLAYWRIGHT_EXECUTABLE_PATH;
    browser = await chromium.launch(executablePath ? { executablePath } : {});
    const context = await browser.newContext({ serviceWorkers: 'block', timezoneId: 'Asia/Shanghai' });
    const purchase = `/api/seckill/${itemId}`;
    const claim = `/api/seckill/coupon/${couponId}`;
    let payingOrder;
    let paymentId;
    await context.route('**/*', route => {
      const req = route.request();
      const url = new URL(req.url());
      const payment = req.method() === 'POST' && url.pathname === '/api/pay-orders' ? req.postDataJSON() : null;
      const write = req.method() === 'POST' && ([purchase, claim].includes(url.pathname)
        || (payingOrder && String(payment?.bizOrderNo) === payingOrder
          && payment.payType === 5 && payment.payChannelCode === 'balance')
        || (paymentId && url.pathname === '/api/pay-orders/' + paymentId));
      const allowed = req.method() === 'GET' || write;
      return url.origin === portal && allowed ? route.continue() : route.abort();
    });
    const { token, ...buyerProfile } = buyer;
    await context.addInitScript(({ token, profile }) => {
      localStorage.setItem('token', token);
      localStorage.setItem('user-info', JSON.stringify(profile));
    }, { token, profile: buyerProfile });
    const page = await context.newPage();
    await page.goto(portal + '/seckill-index.html');

    async function preparePayment(id) {
      payingOrder = id;
      const prepared = page.waitForResponse(res => new URL(res.url()).pathname === '/api/pay-orders'
        && res.request().method() === 'POST', { timeout: 12000 });
      await page.goto(portal + '/pay.html?id=' + id);
      const payment = await prepared;
      assert.ok(payment.ok(), `Preparing payment returned HTTP ${payment.status()}`);
      paymentId = (await payment.text()).trim().replace(/^"(\d+)"$/, '$1');
      assert.match(paymentId, /^\d+$/);
      return paymentId;
    }

    async function payOrder(id, amount, expectedStatus) {
      const before = balance();
      try {
        await preparePayment(id);
        await page.locator('#payPassword').fill(process.env.ZMALL_TEST_DEMO_BUYER_PASSWORD);
        const [paid] = await Promise.all([
          page.waitForResponse(res => new URL(res.url()).pathname === '/api/pay-orders/' + paymentId
            && res.request().method() === 'POST', { timeout: 12000 }),
          page.getByRole('button', { name: '确认余额支付' }).click(),
        ]);
        assert.ok(paid.ok(), `Balance payment returned HTTP ${paid.status()}`);
        await page.getByRole('heading', { name: '支付已确认' }).waitFor({ timeout: 15000 });
        await expect.poll(() => sql('hm-trade', 'SELECT status FROM \`order\` WHERE id=' + id)).toBe(String(expectedStatus));
        assert.equal(balance(), before - amount);
        assert.equal(sql('hm-user', `SELECT COUNT(*) FROM user_balance_ledger WHERE user_id=${buyerId}
          AND pay_order_id=${paymentId} AND operation_type='DEBIT' AND delta=-${amount}`), '1');
        return paymentId;
      } finally {
        payingOrder = undefined;
        paymentId = undefined;
      }
    }

    async function clickSeckill(button, path, result) {
      await expect(button).toBeEnabled();
      const [response] = await Promise.all([
        page.waitForResponse(res => new URL(res.url()).pathname === path && res.request().method() === 'POST', { timeout: 10000 }),
        button.click(),
      ]);
      assert.ok(response.ok(), `${path} returned HTTP ${response.status()}`);
      assert.equal((await response.json()).code, result);
      const title = result !== 0 ? '请勿重复抢购' : path === claim ? '抢券申请已提交' : '抢购成功！';
      const dialog = page.getByRole('dialog', { name: title });
      await expect(dialog).toBeVisible();
      await dialog.getByRole('button', { name: '确定', exact: true }).click();
    }

    const buy = page.locator('.seckill-item').filter({ has: page.locator(`a[href="/item-detail.html?id=${itemId}"]`) })
      .getByRole('button', { name: '立即抢购' });
    await clickSeckill(buy, purchase, 0);
    await expect.poll(activeOrder, { timeout: 15000 }).toMatch(/^\d+$/);
    const orderId = activeOrder();
    assert.equal(sql('hm-trade', `SELECT total_fee FROM \`order\` WHERE id=${orderId}`), '3000');
    assert.equal(Number(sql('hm-item', `SELECT stock FROM item WHERE id=${itemId}`)), stockBefore - 1);
    let itemPaymentId;
    const balanceBeforeTimeout = timeoutMode ? balance() : undefined;
    if (timeoutMode) {
      itemPaymentId = await preparePayment(orderId);
      assert.equal(sql('hm-pay', `SELECT status FROM pay_order WHERE id=${itemPaymentId}`), '1');
      await page.goto(portal + '/seckill-index.html');
    } else if (paidMode) {
      itemPaymentId = await payOrder(orderId, 3000, 2);
      console.log('seckill-item-payment PASS (one debit and pending shipment)');
      await page.goto(portal + '/seckill-index.html');
    } else {
      await clickSeckill(buy, purchase, 2);
      await send('PUT', `/api/orders/${orderId}/cancel`, buyerHeaders, undefined, portal);
      await expect.poll(() => Number(sql('hm-item', `SELECT stock FROM item WHERE id=${itemId}`))).toBe(stockBefore);
      console.log('seckill-item-purchase PASS (unpaid order at the promotion price, duplicate denied, cancelled and restocked)');
    }

    const claimButton = page.locator('.seckill-coupon').filter({ hasText: couponName }).getByRole('button', { name: '立即抢券' });
    await clickSeckill(claimButton, claim, 0);
    const countClaims = () => Number(sql('hm-trade', `SELECT COUNT(*) FROM user_coupon WHERE coupon_id=${couponId} AND user_id=${buyerId}`));
    if (timeoutMode) {
      const couponOrder = () => sql('hm-trade', 'SELECT id FROM \`order\`'
        + ` WHERE coupon_id=${couponId} AND user_id=${buyerId} AND order_type=2 AND status=1`);
      await expect.poll(couponOrder, { timeout: 10000 }).toMatch(/^\d+$/);
      const couponOrderId = couponOrder();
      const internal = await api.post(portal + `/api/pay-orders/internal/biz/${couponOrderId}/timeout-close?userId=${buyerId}&amount=100`,
        { headers: buyerHeaders });
      assert.equal(internal.status(), 404, 'The gateway hides the internal payment closure endpoint');
      assert.equal(sql('hm-pay', `SELECT COUNT(*) FROM pay_order WHERE biz_order_no=${couponOrderId}`), '0');
      assert.equal(redis('GET', 'seckill:item:stock:' + itemId), '2');
      assert.equal(redis('GET', 'seckill:coupon:stock:' + couponId), '2');
      for (const id of [orderId, couponOrderId]) {
        await expect.poll(() => sql('hm-trade', 'SELECT status FROM \`order\` WHERE id=' + id),
          { timeout: 90000, intervals: [1000, 2000] }).toBe('5');
        assert.equal(sql('hm-pay', `SELECT status, result_code FROM pay_order WHERE biz_order_no=${id}`),
          '2\tORDER_EXPIRED');
      }
      const stale = await api.post(portal + '/api/pay-orders/' + itemPaymentId, {
        headers: buyerHeaders, data: { pw: process.env.ZMALL_TEST_DEMO_BUYER_PASSWORD },
      });
      assert.equal(stale.status(), 409, 'A prepared payment cannot debit after timeout');
      assert.equal(sql('hm-user', `SELECT COUNT(*) FROM user_balance_ledger WHERE user_id=${buyerId}
        AND pay_order_id=${itemPaymentId} AND operation_type='DEBIT'`), '0');
      assert.equal(balance(), balanceBeforeTimeout);
      assert.equal(countClaims(), 0);
      assert.equal(Number(sql('hm-item', `SELECT stock FROM item WHERE id=${itemId}`)), stockBefore);
      assert.equal(redis('GET', 'seckill:item:stock:' + itemId), '3');
      assert.equal(redis('GET', 'seckill:coupon:stock:' + couponId), '3');
      assert.equal(sql('hm-trade', `SELECT sold_stock FROM seckill_item WHERE item_id=${itemId}`), '0');
      assert.equal(sql('hm-trade', `SELECT sold_stock FROM seckill_coupon WHERE coupon_id=${couponId}`), '0');
      console.log('seckill-timeout PASS (two automatic closures, stock and coupon inventory restored, stale payment denied)');
      return;
    }
    if (paidMode) {
      const couponOrder = () => sql('hm-trade', 'SELECT id FROM \`order\`'
        + ` WHERE coupon_id=${couponId} AND user_id=${buyerId} AND order_type=2 AND status=1`);
      await expect.poll(couponOrder, { timeout: 15000 }).toMatch(/^\d+$/);
      const couponOrderId = couponOrder();
      assert.equal(countClaims(), 0, 'Paid coupon is not granted before payment');
      const couponPaymentId = await payOrder(couponOrderId, 100, 4);
      await expect.poll(countClaims).toBe(1);
      console.log('seckill-coupon-payment PASS (one debit, completed order and exactly one coupon)');

      const beforeRefunds = balance();
      for (const id of [orderId, couponOrderId]) {
        const refunds = await Promise.all([1, 2].map(() =>
          api.put(workbench + `/api/orders/merchant/${id}/refund`, { headers: sellerHeaders })));
        assert.equal(refunds.filter(response => response.ok()).length, 1, 'Only one concurrent refund may change the order');
        assert.equal(sql('hm-trade', 'SELECT status FROM \`order\` WHERE id=' + id), '5');
      }
      assert.equal(balance(), beforeRefunds + 3100, 'Both merchant refunds must return the amount to the buyer');
      for (const id of [itemPaymentId, couponPaymentId]) {
        assert.equal(sql('hm-user', `SELECT COUNT(*) FROM user_balance_ledger WHERE user_id=${buyerId}
          AND pay_order_id=${id} AND operation_type='REFUND'`), '1');
      }
      assert.equal(countClaims(), 0);
      assert.equal(Number(sql('hm-item', `SELECT stock FROM item WHERE id=${itemId}`)), stockBefore);
      console.log('seckill-merchant-refund PASS (both wallet credits, stock restored and coupon revoked)');
      return;
    }
    await expect.poll(countClaims, { timeout: 15000 }).toBe(1);
    await clickSeckill(claimButton, claim, 2);
    assert.equal(countClaims(), 1);
    console.log('seckill-coupon-claim PASS (free coupon persisted and duplicate denied)');
  } finally {
    try {
      if (browser) await browser.close();
      const orderId = activeOrder();
      if (/^\d+$/.test(orderId)) await send('PUT', `/api/orders/${orderId}/cancel`, buyerHeaders, undefined, portal);
      if (itemAttempted) await send('PUT', `/api/seckill/admin/item/convert/${itemId}`, sellerHeaders);
      if (/^\d+$/.test(couponId || '')) {
        if (timeoutMode) {
          const pending = sql('hm-trade', 'SELECT id FROM \`order\`'
            + ` WHERE coupon_id=${couponId} AND user_id=${buyerId} AND order_type=2 AND status=1`);
          if (/^\d+$/.test(pending)) await send('PUT', `/api/orders/${pending}/cancel`, buyerHeaders, undefined, portal);
        }
        const paidCoupon = paidMode && sql('hm-trade', 'SELECT COUNT(*) FROM \`order\`'
          + ` WHERE coupon_id=${couponId} AND user_id=${buyerId} AND order_type=2 AND status=4`) !== '0';
        if (!paidCoupon) {
          await send('PUT', `/api/seckill/admin/coupon/convert/${couponId}`, sellerHeaders);
          if (!paidMode && !timeoutMode) sql('hm-trade', `DELETE FROM user_coupon WHERE user_id=${buyerId} AND coupon_id=${couponId}`);
          await send('DELETE', `/api/coupons/admin/${couponId}`, sellerHeaders);
        }
      }
    } finally {
      sql('hm-user', `DELETE FROM user WHERE username='${outsiderName}'`);
      await api.dispose();
    }
  }
}

run().catch(error => { console.error(`seckill-live: ${error.message}`); process.exitCode = 1; });
