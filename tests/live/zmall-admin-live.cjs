// Destructive workstation acceptance for the real legacy user-admin page.
// Only disposable, uniquely named accounts created by this script are touched.
const assert = require('node:assert/strict');
const { execFileSync } = require('node:child_process');
const { createHash, randomUUID } = require('node:crypto');
const { setTimeout: delay } = require('node:timers/promises');
const { chromium } = require('playwright');

const base = new URL(process.env.ZMALL_ADMIN_LIVE_URL || 'http://127.0.0.1:18081');
const portal = new URL(process.env.ZMALL_PORTAL_LIVE_URL || 'http://127.0.0.1:18080');
const workbench = new URL(process.env.ZMALL_WORKBENCH_LIVE_URL || 'http://127.0.0.1:18082');
const mysqlContainer = 'zmall-test-full-mysql-1';
const redisContainer = 'zmall-test-full-redis-1';
const replayCheckout = process.env.ZMALL_ADMIN_LIVE_CHECKOUT_REPLAY === '1';
const verifyFulfillment = process.env.ZMALL_ADMIN_LIVE_FULFILLMENT === '1';
const verifyReturns = process.env.ZMALL_ADMIN_LIVE_RETURNS === '1';
const verifySkuReturns = process.env.ZMALL_ADMIN_LIVE_SKU_RETURNS === '1';

function decimalId(body) {
  const match = /^(?:([0-9]{1,20})|"([0-9]{1,20})")$/.exec(body.trim());
  assert.ok(match, 'Expected a decimal identifier from the service');
  return match[1] || match[2];
}

function assertIsolatedTarget() {
  const services = ['nginx', 'mysql', 'redis', 'qdrant', 'rabbitmq', 'nacos', 'seata', 'gateway',
    'user-service', 'cart-service', 'trade-service', 'pay-service', 'item-service', 'social-service', 'ai-outfit'];
  const format = '[{{json .Config.Labels}},{{json .State.Running}},{{json .NetworkSettings.Networks}},'
    + '{{json .NetworkSettings.Ports}},{{json .Mounts}}]';
  let output;
  try {
    output = execFileSync('docker', ['inspect', '--format', format,
      ...services.map(service => `zmall-test-full-${service}-1`)],
    { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] });
  } catch {
    throw new Error('Start the isolated ZMall full-test environment before running admin acceptance');
  }
  const rows = output.trim().split(/\r?\n/);
  assert.equal(rows.length, services.length, 'Missing isolated ZMall test containers');
  for (const [index, service] of services.entries()) {
    const [labels, running, networks, ports, mounts] = JSON.parse(rows[index]);
    assert.ok(running && labels['com.docker.compose.project'] === 'zmall-test'
      && labels['com.docker.compose.service'] === service && labels['com.zmall.deploy.role'] === 'full'
      && labels['com.zmall.deploy.mode'] === 'container', `Expected isolated full-test ${service} container`);
    const allowedNetworks = service === 'nginx' && networks['zmall-test_admin-ingress']
      ? ['zmall-test_admin-ingress', 'zmall-test_full-net'] : ['zmall-test_full-net'];
    assert.deepEqual(Object.keys(networks).sort(), allowedNetworks, `Unexpected network for ${service}`);
    if (['mysql', 'redis', 'qdrant'].includes(service)) {
      const dataDirectory = { mysql: '/var/lib/mysql', redis: '/data', qdrant: '/qdrant/storage' }[service];
      assert.ok(mounts.some(mount => mount.Type === 'volume' && mount.Destination === dataDirectory
        && mount.Name === `zmall-test_full-${service}-data`), `Expected isolated ${service} data volume`);
    }
    if (service === 'nginx') {
      const endpoints = [[base, 18081], [portal, 18080]];
      if (verifyFulfillment || verifyReturns) endpoints.push([workbench, 18082]);
      for (const [url, internalPort] of endpoints) {
        assert.ok(url.protocol === 'http:' && url.hostname === '127.0.0.1' && url.pathname === '/'
          && !url.username && !url.password && !url.search && !url.hash, 'Use a plain HTTP loopback origin');
        assert.ok(ports[`${internalPort}/tcp`]?.some(port =>
          port.HostIp === '127.0.0.1' && port.HostPort === url.port),
        `Port ${internalPort} must point to the isolated full-test nginx container`);
      }
    }
  }
}

function mysql(sql) {
  return execFileSync('docker', [
    'exec', mysqlContainer, 'sh', '-lc',
    'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --default-character-set=utf8mb4 --protocol=TCP -uroot -N -B hm-user -e "$1"',
    'codex-sql', sql,
  ], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] }).trim();
}

function mysqlDb(database, sql) {
  return execFileSync('docker', [
    'exec', mysqlContainer, 'sh', '-lc',
    'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --default-character-set=utf8mb4 --protocol=TCP -uroot -N -B "$1" -e "$2"',
    'codex-sql', database, sql,
  ], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] }).trim();
}

function revokeAdminToken(userId) {
  execFileSync('docker', [
    'exec', redisContainer, 'sh', '-lc',
    'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli SET "$1" 1 EX 86400 >/dev/null',
    'codex-revoke', `auth:revoked-user:${userId}`,
  ], { stdio: ['ignore', 'pipe', 'pipe'] });
}

function revokedAdminTokenExists(userId) {
  return execFileSync('docker', [
    'exec', redisContainer, 'sh', '-lc',
    'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli --raw EXISTS "$1"',
    'codex-revoke-check', `auth:revoked-user:${userId}`,
  ], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] }).trim() === '1';
}

function erasedUserMarkerExists(userId) {
  return execFileSync('docker', [
    'exec', redisContainer, 'sh', '-lc',
    'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli --raw EXISTS "$1"',
    'codex-erasure-check', `account:erased:${userId}`,
  ], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] }).trim() === '1';
}

function memoryCounts(userId, seed = false) {
  const script = `
import asyncio, json, sys, uuid
from app.api.deps import get_qdrant_searcher
from app.core.config import settings
from qdrant_client.http.models import FieldCondition, Filter, MatchValue, PointStruct
from shared.qdrant_client.user_memory import COLLECTION_USER_MEMORIES

user_id = int(sys.argv[1])
assert user_id > 0 and settings.qdrant_host == 'qdrant'
client = asyncio.run(get_qdrant_searcher()).client
selector = Filter(must=[FieldCondition(key='user_id', match=MatchValue(value=user_id))])
counts = []
for name in COLLECTION_USER_MEMORIES:
    if sys.argv[2] == 'seed':
        size = client.get_collection(name).config.params.vectors.size
        point_id = str(uuid.uuid5(uuid.NAMESPACE_URL, f'zmall-erasure-e2e/{user_id}/{name}'))
        vector = [1.0] + [0.0] * (size - 1)
        client.upsert(name, points=[PointStruct(id=point_id, vector=vector, payload={'user_id': user_id})], wait=True)
    counts.append(client.count(name, count_filter=selector, exact=True).count)
print(json.dumps(counts))
`;
  const output = execFileSync('docker', ['exec', 'zmall-test-full-ai-outfit-1', 'python', '-c', script,
    String(userId), seed ? 'seed' : 'count'], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] });
  const counts = JSON.parse(output);
  assert.ok(Array.isArray(counts) && counts.length === 3 && counts.every(Number.isSafeInteger),
    'Expected counts for the three personal memory collections');
  return counts;
}

function idForUsername(username) {
  const result = mysql(`SELECT id FROM user WHERE username='${username}' LIMIT 1`);
  return result ? Number(result) : null;
}

async function lookupUser(page, username) {
  return page.evaluate(async name => {
    const token = sessionStorage.getItem('zmall-platform-token');
    const response = await fetch(`/api/users/admin/page?pageNo=1&pageSize=200&keyword=${encodeURIComponent(name)}`, {
      headers: { authorization: `Bearer ${token}` },
    });
    if (!response.ok) throw new Error(`Admin user lookup failed with HTTP ${response.status}`);
    const body = await response.json();
    return (body.list || []).find(user => user.username === name) || null;
  }, username);
}

async function exerciseBuyerCommerce(browser, username, password) {
  assert.ok(['127.0.0.1', 'localhost', '[::1]'].includes(portal.hostname),
    'Refusing to send test credentials or writes to a non-loopback storefront');
  assert.equal(portal.protocol, 'http:', 'This test expects the local workstation HTTP storefront');
  const context = await browser.newContext({ serviceWorkers: 'block' });
  let orderId = null;
  let token = null;
  let cancelled = false;
  try {
    await context.route('**/*', route => {
      const origin = new URL(route.request().url()).origin;
      return origin === portal.origin ? route.continue() : route.abort();
    });
    // A pay page creates a pending payment order on entry. Keep this lifecycle focused on
    // a canceled, unpaid order so account erasure can verify the retained order/audit boundary
    // without leaving an outstanding payment or enabling simulated wallet recharge.
    await context.route('**/api/pay-orders', route => route.abort());
    const page = await context.newPage();
    page.setDefaultTimeout(15000);
    await page.goto(new URL('/login.html', portal).href);
    await page.locator('#login-username').fill(username);
    await page.locator('#login-password').fill(password);
    await Promise.all([
      page.waitForURL(url => url.origin === portal.origin && url.pathname === '/'),
      page.getByRole('button', { name: '登录', exact: true }).click(),
    ]);
    token = await page.evaluate(() => localStorage.getItem('token'));
    assert.ok(token, 'Buyer UI login must establish the real storefront session');

    await page.goto(new URL('/index.html', portal).href);
    const firstProduct = page.locator('#home-products .zm-product-info h3 a').first();
    await firstProduct.waitFor({ state: 'visible' });
    const detailUrl = new URL(await firstProduct.getAttribute('href'), portal);
    const itemId = detailUrl.searchParams.get('id');
    assert.ok(itemId && /^\d+$/.test(itemId), 'The storefront must link to a real catalog item');
    const browseResponse = page.waitForResponse(response =>
      new URL(response.url()).pathname === '/api/browse-history' && response.request().method() === 'POST');
    await firstProduct.click();
    assert.ok((await browseResponse).ok(), 'Opening the live item must record buyer browsing history');
    await page.locator('.commerce-detail').waitFor({ state: 'visible' });
    const addToCart = page.getByRole('button', { name: '加入购物车', exact: true });
    await addToCart.waitFor({ state: 'visible' });
    assert.equal(await addToCart.isEnabled(), true, 'The live default SKU must be purchasable');

    const favoriteResponse = page.waitForResponse(response =>
      new URL(response.url()).pathname === `/api/favorites/${itemId}`
      && response.request().method() === 'POST');
    const wardrobeResponse = page.waitForResponse(response =>
      new URL(response.url()).pathname === '/api/wardrobe' && response.request().method() === 'POST', { timeout: 3000 })
      .catch(() => null);
    await page.getByRole('button', { name: '♡ 收藏', exact: true }).click();
    const favoriteResult = await favoriteResponse;
    assert.ok(favoriteResult.ok(), `Favorite creation must succeed through the real API (HTTP ${favoriteResult.status()})`);
    await page.getByRole('button', { name: '♥ 已收藏', exact: true }).waitFor();
    await wardrobeResponse;

    const cartResponse = page.waitForResponse(response =>
      new URL(response.url()).pathname === '/api/carts' && response.request().method() === 'POST');
    await addToCart.click();
    const cartResult = await cartResponse;
    assert.ok(cartResult.ok(), `Adding the live SKU to the cart must succeed (HTTP ${cartResult.status()})`);
    await page.getByText('已加入购物车', { exact: false }).waitFor();

    await page.goto(new URL('/cart.html', portal).href);
    const cartRow = page.locator('.commerce-cart-item').first();
    await cartRow.waitFor({ state: 'visible' });
    await page.getByRole('button', { name: '继续结算', exact: true }).click();
    await page.waitForURL(url => url.origin === portal.origin && url.pathname === '/order-confirm.html');
    await page.getByRole('button', { name: '新增地址', exact: true }).click();
    await page.locator('#addr-contact').fill('自动化验收');
    await page.locator('#addr-mobile').fill('13800000000');
    await page.locator('#addr-province').fill('浙江省');
    await page.locator('#addr-city').fill('杭州市');
    await page.locator('#addr-town').fill('西湖区');
    await page.locator('#addr-street').fill('隔离验收地址');
    await page.locator('#addr-default').check();
    await page.locator('.addr-modal .btn-submit').click();
    await page.locator('.addr-modal').waitFor({ state: 'hidden' });
    await page.locator('.commerce-addresses .commerce-address-option').first().waitFor({ state: 'visible' });

    const checkoutAttempts = [];
    let initialCheckoutStatus;
    if (replayCheckout) {
      await context.route('**/api/orders', async route => {
        const request = route.request();
        if (request.method() !== 'POST') return route.fallback();
        checkoutAttempts.push({ key: request.headers()['idempotency-key'], body: request.postDataJSON() });
        if (checkoutAttempts.length !== 1) return route.continue();
        const response = await route.fetch({ maxRetries: 0 });
        initialCheckoutStatus = response.status();
        if (!response.ok()) return route.fulfill({ response });
        orderId = decimalId(await response.text());
        return route.abort('failed');
      });
    }
    const submit = page.getByRole('button', { name: '提交订单', exact: true });
    let nextSubmit = submit;
    if (replayCheckout) {
      await submit.click();
      nextSubmit = page.getByRole('button', { name: '重试上一笔提交' });
      await nextSubmit.waitFor();
      assert.ok(orderId, `The first order must commit before its response is lost (HTTP ${initialCheckoutStatus})`);
      await page.reload();
    }
    const [created] = await Promise.all([
      page.waitForResponse(response => new URL(response.url()).pathname === '/api/orders' && response.request().method() === 'POST'),
      nextSubmit.click(),
    ]);
    assert.ok(created.ok(), `Real checkout must create an order (HTTP ${created.status()})`);
    await page.waitForURL(url => url.origin === portal.origin && url.pathname === '/pay.html');
    const routedOrderId = new URL(page.url()).searchParams.get('id');
    if (replayCheckout) {
      assert.equal(routedOrderId, orderId, 'Retry must resolve to the order created by the first request');
      assert.equal(checkoutAttempts.length, 2);
      assert.ok(checkoutAttempts[0].key, 'Checkout must send an idempotency key');
      assert.deepEqual(checkoutAttempts[1], checkoutAttempts[0], 'Retry must use the original request key and body');
    }
    orderId = routedOrderId;
    assert.ok(orderId && /^\d{1,20}$/.test(orderId), 'Checkout must return a numeric order ID');
    const immediateOrderState = await page.evaluate(async id => {
      const order = await axios.get('/orders/' + encodeURIComponent(id));
      return { status: order.status, statusText: order.statusText, createTime: order.createTime };
    }, orderId);
    console.log(`checkout-order: immediate status=${immediateOrderState.status} (${immediateOrderState.statusText}), created=${immediateOrderState.createTime}`);
    await page.goto(new URL('/order.html', portal).href);
    const orderCard = page.locator('.order-card').filter({ hasText: String(orderId) });
    await orderCard.waitFor({ state: 'visible' });
    const orderStatusLabel = await orderCard.locator('.status').innerText();
    console.log(`checkout-order: list status=${orderStatusLabel}`);
    assert.equal(orderStatusLabel, '待付款', `The checkout order should be awaiting payment, got ${orderStatusLabel}`);
    const cancelButton = orderCard.getByRole('button', { name: '取消订单', exact: true });
    assert.equal(await cancelButton.count(), 1, `Unpaid order UI should expose one cancel action (status ${orderStatusLabel})`);
    let cancelResponseStatus = null;
    page.on('response', response => {
      const url = new URL(response.url());
      if (url.pathname.endsWith('/cancel') && response.request().method() === 'PUT') {
        cancelResponseStatus = response.status();
      }
    });
    page.once('dialog', dialog => dialog.accept());
    await orderCard.getByRole('button', { name: '取消订单', exact: true }).click();
    await orderCard.getByText('已关闭', { exact: true }).waitFor();
    assert.equal(cancelResponseStatus, 200, 'The buyer cancel action must receive a successful real API response');
    cancelled = true;

    // Leave one disposable cart row in place so the subsequent account-erasure step
    // exercises cart cleanup too; the canceled order restores the item stock first.
    await page.goto(detailUrl.href);
    const reAdd = page.getByRole('button', { name: '加入购物车', exact: true });
    await reAdd.waitFor({ state: 'visible' });
    const reAddResponse = page.waitForResponse(response =>
      new URL(response.url()).pathname === '/api/carts' && response.request().method() === 'POST');
    await reAdd.click();
    assert.ok((await reAddResponse).ok(), 'A disposable cart row must remain for the erasure check');
    await page.getByText('已加入购物车', { exact: false }).waitFor();
    return { itemId: Number(itemId), orderId, token, checkout: checkoutAttempts[0] };
  } finally {
    // If a browser assertion fails after order creation, try to close only this generated order
    // before the outer admin cleanup attempts account erasure.
    if (orderId && !cancelled && token) {
      await context.request.put(new URL(`/api/orders/${orderId}/cancel`, portal).href, {
        headers: { authorization: `Bearer ${token}` },
      }).then(response => { if (response.ok()) cancelled = true; }).catch(() => {});
    }
    await context.close();
  }
}

async function exerciseWalletFulfillment(browser) {
  const buyerPassword = process.env.ZMALL_TEST_DEMO_BUYER_PASSWORD;
  const merchantPassword = process.env.ZMALL_TEST_DEMO_MERCHANT_PASSWORD;
  assert.ok(buyerPassword && merchantPassword, 'The isolated demo account passwords are required for fulfillment');
  const context = await browser.newContext({ serviceWorkers: 'block' });
  const merchantContext = await browser.newContext({ serviceWorkers: 'block', viewport: { width: 1440, height: 960 } });
  try {
    const at = path => new URL(path, portal).href;
    const api = context.request;
    async function demoSession(username, password, expectedId, role) {
      const response = await api.post(at('/api/users/login'), { data: { username, password } });
      assert.ok(response.ok(), `Demo login returned HTTP ${response.status()}`);
      const session = await response.json();
      assert.equal(String(session.id), expectedId, 'Only the seeded demo identity may be used');
      assert.equal(Number(session.role), role);
      assert.ok(session.token);
      return session;
    }
    const buyer = await demoSession('demo_buyer', buyerPassword, '900000001', 1);
    const merchant = await demoSession('demo_merchant', merchantPassword, '900000002', 2);
    const buyerHeaders = { authorization: `Bearer ${buyer.token}` };
    const balanceBefore = Number(mysql('SELECT balance FROM user WHERE id=900000001'));
    const fixtureItemId = verifySkuReturns ? 900000002 : 900000001;
    const taskId = verifyReturns ? null : randomUUID();
    const outfitItem = { itemId: 900000001, num: 1, name: '隔离验收搭配', price: 100, stock: 999 };
    if (taskId) {
      const record = await api.post(at('/api/items/outfit/records'), {
        headers: buyerHeaders,
        data: { taskId, outfitIndex: 0, outfitJson: JSON.stringify({ items: [outfitItem] }), vtonResultUrl: '/uploads/acceptance/outfit.svg',
          accepted: 0, acceptedAction: 'pending', creditsConsumed: 0 },
      });
      assert.ok(record.ok(), `Synthetic outfit record returned HTTP ${record.status()}`);
    }
    const beforeStock = Number(mysqlDb('hm-item', `SELECT stock FROM item WHERE id=${fixtureItemId} AND creater=900000002`));
    const priceTable = verifyReturns && !verifySkuReturns ? 'item' : 'sku';
    const amount = Number(mysqlDb('hm-item', `SELECT price FROM ${priceTable} WHERE id=${fixtureItemId}`));
    if (verifySkuReturns) {
      assert.equal(Number(mysqlDb('hm-item', `SELECT stock FROM sku WHERE id=${fixtureItemId}`)), beforeStock,
        'The dedicated SKU demo item must have consistent starting inventory');
    }
    assert.ok(Number.isSafeInteger(amount) && amount > 0 && balanceBefore >= amount);

    await context.addInitScript(({ origin, session: { token, ...user }, taskId, outfitItem }) => {
      if (location.origin !== origin) return;
      localStorage.setItem('token', token);
      localStorage.setItem('user-info', JSON.stringify(user));
      if (location.pathname === '/order-confirm.html') {
        localStorage.setItem('selectedCarts', JSON.stringify([outfitItem]));
        if (taskId) localStorage.setItem('pendingOutfitOrder', JSON.stringify({ taskId, outfitIndex: 0 }));
      }
    }, { origin: portal.origin, session: buyer, taskId, outfitItem });
    await context.route('**/*', route => new URL(route.request().url()).origin === portal.origin ? route.continue() : route.abort());
    let payId;
    let debitRequests = 0;
    await context.route(/\/api\/pay-orders\/\d+$/, async route => {
      if (route.request().method() !== 'POST') return route.fallback();
      debitRequests++;
      const response = await route.fetch({ maxRetries: 0 });
      if (!response.ok() || debitRequests > 1) return route.fulfill({ response });
      payId = new URL(route.request().url()).pathname.split('/').pop();
      return route.abort('failed');
    });
    const page = await context.newPage();
    page.setDefaultTimeout(15000);
    const waitForPayment = () => page.waitForResponse(response => new URL(response.url()).pathname === '/api/pay-orders'
      && response.request().method() === 'POST');
    let orderId;
    let prepared;
    if (verifyReturns) {
      const checkout = await api.post(at('/api/orders'), {
        headers: { ...buyerHeaders, 'Idempotency-Key': randomUUID() },
        data: { addressId: 900000001, paymentType: 3, details: [{ itemId: fixtureItemId, skuId: fixtureItemId, num: 1 }] },
      });
      assert.ok(checkout.ok(), `Return fixture order returned HTTP ${checkout.status()}`);
      orderId = decimalId(await checkout.text());
      [prepared] = await Promise.all([waitForPayment(), page.goto(at('/pay.html?id=' + orderId))]);
    } else {
      await page.goto(at('/order-confirm.html'));
      await page.locator('.commerce-order-item').getByText('￥' + (amount / 100).toFixed(2), { exact: true }).waitFor();
      const [checkout, payment] = await Promise.all([
        page.waitForResponse(response => new URL(response.url()).pathname === '/api/orders'
          && response.request().method() === 'POST'),
        waitForPayment(),
        page.getByRole('button', { name: '提交订单', exact: true }).click(),
      ]);
      assert.ok(checkout.ok(), `Fulfillment checkout returned HTTP ${checkout.status()}`);
      orderId = decimalId(new URL(page.url()).searchParams.get('id') || '');
      const detail = checkout.request().postDataJSON().details[0];
      assert.equal(String(detail.skuId), '900000001');
      assert.equal(mysqlDb('hm-item', `SELECT order_id FROM ai_outfit_record WHERE task_id='${taskId}' AND user_id=900000001`), orderId);
      console.log('outfit-checkout: PASS (current SKU quote and real order linked to a synthetic outfit record)');
      prepared = payment;
    }
    const orderUrl = at('/api/orders/' + orderId);
    assert.ok(prepared.ok(), `Payment preparation returned HTTP ${prepared.status()}`);
    assert.equal(mysqlDb('hm-trade', 'SELECT total_fee FROM \`order\` WHERE id=' + orderId), String(amount),
      `Order total must match the ${priceTable} fixture price`);
    await page.locator('#payPassword').fill(buyerPassword);
    const isDebitRequest = request => /\/api\/pay-orders\/\d+$/.test(new URL(request.url()).pathname)
      && request.method() === 'POST';
    const [debitOutcome] = await Promise.all([
      Promise.race([
        page.waitForEvent('requestfailed', isDebitRequest).then(() => null),
        page.waitForResponse(response => isDebitRequest(response.request())).then(response => response.status()),
      ]),
      page.getByRole('button', { name: '确认余额支付' }).click(),
    ]);
    assert.equal(debitOutcome, null, `Expected the committed debit response to be lost, received HTTP ${debitOutcome}`);
    assert.match(payId || '', /^\d{1,20}$/);

    let status;
    for (let attempt = 0; attempt < 25; attempt++) {
      const response = await api.get(orderUrl, { headers: buyerHeaders });
      if (response.ok()) status = (await response.json()).status;
      if (status === 2) break;
      await delay(400);
    }
    assert.equal(status, 2, 'Trade must record the confirmed payment after the response was lost');
    const paidHeading = page.getByRole('heading', { name: '该订单已付款' });
    if (!await paidHeading.isVisible()) await page.getByRole('button', { name: '重新查询支付状态' }).click();
    await paidHeading.waitFor();
    await page.getByRole('link', { name: '查看订单状态' }).click();
    await page.getByRole('heading', { name: '支付已确认' }).waitFor();
    assert.equal(debitRequests, 1);
    assert.equal(mysql('SELECT balance FROM user WHERE id=900000001'), String(balanceBefore - amount));
    assert.equal(mysql(`SELECT COUNT(*) FROM user_balance_ledger WHERE user_id=900000001 AND pay_order_id=${payId} AND operation_type='DEBIT' AND delta=-${amount}`), '1');

    await merchantContext.route('**/*', route => new URL(route.request().url()).origin === workbench.origin
      ? route.continue() : route.abort());
    const merchantPage = await merchantContext.newPage();
    merchantPage.setDefaultTimeout(15000);
    await merchantPage.goto(new URL('/login.html', workbench).href);
    await merchantPage.getByPlaceholder('请输入用户名').fill('demo_merchant');
    await merchantPage.getByPlaceholder('请输入密码').fill(merchantPassword);
    await merchantPage.getByRole('button', { name: /登\s*录/ }).click();
    await merchantPage.locator('#zma-main').waitFor();
    const menu = merchantPage.locator('#zma-navigation');
    await menu.locator('.el-menu-item').filter({ hasText: '订单列表' }).click();
    const orderRow = merchantPage.locator('.el-table__fixed-right tr.el-table__row').filter({ hasText: orderId });
    await orderRow.getByRole('button', { name: '发货', exact: true }).click();
    const shipmentDialog = merchantPage.getByRole('dialog', { name: '订单发货' });
    await shipmentDialog.getByPlaceholder('选择或输入物流公司').click();
    await merchantPage.getByText('顺丰速运', { exact: true }).click();
    await shipmentDialog.getByPlaceholder('请输入物流单号').fill('ZMALL-TEST-' + orderId);
    await shipmentDialog.getByRole('button', { name: '确认发货', exact: true }).click();
    const [shipment] = await Promise.all([
      merchantPage.waitForResponse(response => new URL(response.url()).pathname === `/api/orders/merchant/${orderId}/ship`
        && response.request().method() === 'PUT'),
      merchantPage.locator('.el-message-box').getByRole('button', { name: /确\s*定/ }).click(),
    ]);
    assert.ok(shipment.ok(), `Merchant shipment returned HTTP ${shipment.status()}`);
    if (verifyReturns) {
      await exerciseMerchantReturns(page, merchantPage, api, { orderId, payId, amount, balanceBefore, beforeStock, merchant, fixtureItemId });
      return;
    }
    await page.goto(at('/order.html'));
    const card = page.locator('.order-card').filter({ hasText: orderId });
    page.on('dialog', dialog => dialog.accept());
    const [received] = await Promise.all([
      page.waitForResponse(response => new URL(response.url()).pathname === '/api/orders/' + orderId + '/confirm'
        && response.request().method() === 'PUT'),
      card.getByRole('button', { name: '确认收货', exact: true }).click(),
    ]);
    assert.ok(received.ok(), `Buyer receipt returned HTTP ${received.status()}`);
    assert.equal(mysqlDb('hm-trade', 'SELECT status FROM \`order\` WHERE id=' + orderId), '4');
    console.log('wallet-fulfillment: PASS (one real wallet debit, merchant shipment and buyer receipt)');

    const suffix = Date.now().toString(36);
    async function publishCoupon(name, purchasePrice) {
      const response = await api.post(at('/api/coupons/admin'), {
        headers: { authorization: `Bearer ${merchant.token}` },
        data: { name, type: 1, couponType: 1, discountValue: 500, thresholdAmount: 1000,
          purchasePrice, scopeType: 2, itemIds: [900000001], validDays: 7, totalCount: 10, perUserLimit: 1 },
      });
      assert.ok(response.ok(), `Merchant coupon creation returned HTTP ${response.status()}`);
      return decimalId(mysqlDb('hm-trade', `SELECT id FROM coupon WHERE name='${name}' AND creater=900000002`));
    }
    const freeName = '隔离验收免费券-' + suffix;
    const paidName = '隔离验收费券-' + suffix;
    const freeCouponId = await publishCoupon(freeName, 0);
    const paidCouponId = await publishCoupon(paidName, 100);
    await page.goto(at('/coupon-center.html'));
    const freeCard = page.locator('.coupon-card').filter({ hasText: freeName });
    const [claimed] = await Promise.all([
      page.waitForResponse(response => new URL(response.url()).pathname === `/api/coupons/${freeCouponId}/receive`
        && response.request().method() === 'POST'),
      freeCard.getByRole('button', { name: '领取', exact: true }).click(),
    ]);
    assert.ok(claimed.ok(), `Free coupon claim returned HTTP ${claimed.status()}`);
    await freeCard.getByRole('button', { name: '已领取', exact: true }).waitFor();
    assert.equal(mysqlDb('hm-trade', `SELECT COUNT(*) FROM user_coupon WHERE user_id=900000001 AND coupon_id=${freeCouponId}`), '1');

    await page.locator('.coupon-card').filter({ hasText: paidName }).getByRole('button', { name: '购买', exact: true }).click();
    const [purchased] = await Promise.all([
      page.waitForResponse(response => new URL(response.url()).pathname === `/api/coupons/${paidCouponId}/purchase`
        && response.request().method() === 'POST'),
      page.getByRole('button', { name: '确认购买', exact: true }).click(),
    ]);
    assert.ok(purchased.ok(), `Paid coupon order creation returned HTTP ${purchased.status()}`);
    const couponOrderId = decimalId(await purchased.text());
    const couponBalanceBefore = Number(mysql('SELECT balance FROM user WHERE id=900000001'));
    await page.goto(at('/pay.html?id=' + couponOrderId));
    await page.locator('#payPassword').fill(buyerPassword);
    await page.getByRole('button', { name: '确认余额支付' }).click();
    await page.getByRole('heading', { name: '支付已确认' }).waitFor();
    assert.equal(mysql('SELECT balance FROM user WHERE id=900000001'), String(couponBalanceBefore - 100));
    assert.equal(mysqlDb('hm-trade', `SELECT COUNT(*) FROM user_coupon WHERE user_id=900000001 AND coupon_id=${paidCouponId}`), '1');
    assert.equal(mysqlDb('hm-trade', 'SELECT status FROM \`order\` WHERE id=' + couponOrderId), '4');
    console.log('merchant-coupons: PASS (published, claimed and bought with one test wallet debit)');

    await menu.locator('.el-menu-item').filter({ hasText: '商品列表' }).click();
    const itemRow = merchantPage.locator('.el-table__fixed-right tr.el-table__row').filter({ hasText: '演示白色上衣' });
    for (const [label, itemStatus] of [['下架', 2], ['上架', 1]]) {
      await itemRow.getByRole('button', { name: label, exact: true }).click();
      const [updated] = await Promise.all([
        merchantPage.waitForResponse(response => new URL(response.url()).pathname === `/api/items/admin/status/900000001/${itemStatus}`
          && response.request().method() === 'PUT'),
        merchantPage.locator('.el-message-box').getByRole('button', { name: /确\s*定/ }).click(),
      ]);
      assert.ok(updated.ok(), `Product listing update returned HTTP ${updated.status()}`);
      assert.equal(mysqlDb('hm-item', 'SELECT status FROM item WHERE id=900000001'), String(itemStatus));
    }
    const [profit, trend] = await Promise.all([
      merchantPage.waitForResponse(response => new URL(response.url()).pathname === '/api/orders/merchant/profit-stats'),
      merchantPage.waitForResponse(response => new URL(response.url()).pathname === '/api/orders/merchant/profit-trend'),
      menu.locator('.el-menu-item').filter({ hasText: '利润统计' }).click(),
    ]);
    assert.ok(profit.ok() && trend.ok(), `Profit summary and trend returned HTTP ${profit.status()} and ${trend.status()}`);
    console.log('merchant-workbench: PASS (live product delisting/relisting and profit data)');
  } finally {
    await context.close();
    await merchantContext.close();
  }
}

async function exerciseMerchantReturns(page, merchantPage, api, fixture) {
  const { orderId, payId, amount, balanceBefore, beforeStock, merchant, fixtureItemId } = fixture;
  const stock = () => Number(mysqlDb('hm-item', `SELECT stock FROM item WHERE id=${fixtureItemId}`));
  const balance = () => Number(mysql('SELECT balance FROM user WHERE id=900000001'));
  const status = () => mysqlDb('hm-trade', 'SELECT status FROM \`order\` WHERE id=' + orderId);
  const merchantHeaders = { Authorization: 'Bearer ' + merchant.token };
  const merchantRow = merchantPage.locator('.el-table__fixed-right tr.el-table__row').filter({ hasText: orderId });
  const buyerCard = page.locator('.order-card').filter({ hasText: orderId });
  page.on('dialog', dialog => dialog.accept());
  await page.goto(new URL('/order.html', portal).href);
  async function buyerAction(label, endpoint, expected) {
    const [response] = await Promise.all([
      page.waitForResponse(res => new URL(res.url()).pathname === `/api/orders/${orderId}/${endpoint}`
        && res.request().method() === 'PUT', { timeout: 10000 }),
      buyerCard.getByRole('button', { name: label, exact: true }).click(),
    ]);
    assert.ok(response.ok(), `${label} returned HTTP ${response.status()}`);
    assert.equal(status(), expected);
  }
  async function refreshMerchant() {
    await merchantPage.reload();
    const menu = merchantPage.locator('#zma-navigation .el-menu-item').filter({ hasText: '订单列表' });
    if (!await merchantRow.count()) await menu.click();
    await merchantRow.waitFor();
  }
  async function review(label, endpoint) {
    await merchantRow.getByRole('button', { name: label, exact: true }).click();
    const [response] = await Promise.all([
      merchantPage.waitForResponse(res => new URL(res.url()).pathname === `/api/orders/merchant/${orderId}/${endpoint}`
        && res.request().method() === 'PUT', { timeout: 10000 }),
      merchantPage.locator('.el-message-box').getByRole('button', { name: /确\s*定/ }).click(),
    ]);
    return response;
  }
  assert.equal(stock(), beforeStock - 1);
  await buyerAction('申请退货', 'return', '7');
  await buyerAction('取消退货', 'cancel-return', '3');
  await buyerAction('申请退货', 'return', '7');
  await refreshMerchant();
  assert.ok((await review('拒绝退货', 'reject-return')).ok());
  assert.equal(status(), '8');
  assert.equal(balance(), balanceBefore - amount);
  assert.equal(stock(), beforeStock - 1);
  console.log('merchant-return-reject PASS (buyer withdrawal, seller rejection, no refund or stock increase)');

  await page.reload();
  await buyerAction('再次申请退货', 'return', '7');
  await refreshMerchant();
  let duplicate;
  const approvalUrl = new URL(`/api/orders/merchant/${orderId}/approve-return`, workbench).href;
  await merchantPage.route(approvalUrl, async route => {
    if (route.request().method() !== 'PUT') return route.continue();
    duplicate = api.put(approvalUrl, { headers: merchantHeaders });
    await route.continue();
  }, { times: 1 });
  const response = await review('通过退货', 'approve-return');
  assert.ok(duplicate, 'The simultaneous approval request must have started');
  const other = await duplicate;
  assert.equal([response, other].filter(result => result.ok()).length, 1, 'Only one approval may succeed');
  assert.equal([response, other].find(result => !result.ok()).status(), 409);
  assert.equal(status(), '5');
  assert.equal(balance(), balanceBefore);
  assert.equal(mysql(`SELECT COUNT(*) FROM user_balance_ledger WHERE user_id=900000001 AND pay_order_id=${payId}
    AND operation_type='REFUND' AND delta=${amount}`), '1');
  assert.equal(stock(), verifySkuReturns ? beforeStock - 1 : beforeStock);
  console.log(`merchant-return-approve PASS (one approval/refund; ${verifySkuReturns ? 'SKU waits for physical receipt' : 'stock restored once'})`);
  if (!verifySkuReturns) return;

  const skuStock = () => Number(mysqlDb('hm-item', `SELECT stock FROM sku WHERE id=${fixtureItemId}`));
  assert.equal(skuStock(), beforeStock - 1);
  assert.equal(mysqlDb('hm-trade', `SELECT COUNT(*) FROM inventory_return_authorization WHERE order_id=${orderId}`), '1');
  const receiptUrl = new URL(`/api/orders/merchant/${orderId}/return-receipts`, workbench).href;
  let original;
  await merchantPage.route(receiptUrl, async route => {
    const request = route.request();
    const committed = await route.fetch({ maxRetries: 0 });
    if (!committed.ok()) return route.fulfill({ response: committed });
    original = { body: request.postData(), key: request.headers()['idempotency-key'] };
    return route.abort('failed');
  }, { times: 1 });
  await refreshMerchant();
  await merchantRow.getByRole('button', { name: '详情', exact: true }).click();
  let details = merchantPage.getByRole('dialog', { name: '订单详情', exact: true });
  const quantity = details.getByRole('spinbutton');
  await quantity.fill('1');
  await quantity.press('Tab');
  await Promise.all([
    merchantPage.waitForEvent('requestfailed', request => request.url() === receiptUrl && request.method() === 'POST'),
    details.getByRole('button', { name: '登记退货收货', exact: true }).click(),
  ]);
  await details.getByRole('button', { name: '重试上一笔登记' }).waitFor();
  assert.ok(original);
  await refreshMerchant();
  await merchantRow.getByRole('button', { name: '详情', exact: true }).click();
  details = merchantPage.getByRole('dialog', { name: '订单详情', exact: true });
  const [receipt] = await Promise.all([
    merchantPage.waitForResponse(result => result.url() === receiptUrl && result.request().method() === 'POST', { timeout: 15000 }),
    details.getByRole('button', { name: '重试上一笔登记' }).click(),
  ]);
  assert.ok(receipt.ok(), `Receipt replay returned HTTP ${receipt.status()}`);
  assert.equal(receipt.request().postData(), original.body);
  assert.equal(receipt.request().headers()['idempotency-key'], original.key);
  const { receiptId } = await receipt.json();
  assert.match(receiptId, /^[a-f0-9-]{36}$/);
  for (let attempt = 0; attempt < 40 && skuStock() !== beforeStock; attempt++) await delay(500);
  assert.equal(skuStock(), beforeStock);
  assert.equal(stock(), beforeStock);
  assert.equal(mysqlDb('hm-trade', `SELECT COUNT(*) FROM inventory_return_receipt WHERE order_id=${orderId}`), '1');
  assert.equal(mysqlDb('hm-trade', `SELECT status FROM inventory_recovery_task WHERE reason='RETURN_RECEIVED:${receiptId}'`), 'SUCCEEDED');
  await details.getByRole('button', { name: '刷新收货状态' }).click();
  await details.getByText('已入库', { exact: true }).waitFor();
  assert.equal(await details.getByRole('button', { name: '登记退货收货', exact: true }).count(), 0);
  console.log('merchant-sku-return-receipt PASS (lost reply replayed with the same key, one receipt and one SKU restoration)');
}

async function run() {
  assert.equal(process.env.ZMALL_ADMIN_LIVE_WRITE, '1',
    'Set ZMALL_ADMIN_LIVE_WRITE=1 to enable this local account-management acceptance test');
  assertIsolatedTarget();
  if (verifySkuReturns) assert.ok(verifyReturns, 'SKU return verification requires the return acceptance mode');
  if (verifyReturns) {
    const browser = await chromium.launch(process.env.PLAYWRIGHT_EXECUTABLE_PATH
      ? { executablePath: process.env.PLAYWRIGHT_EXECUTABLE_PATH }
      : process.platform === 'win32' ? { channel: process.env.PLAYWRIGHT_CHANNEL || 'msedge' } : {});
    try {
      await exerciseWalletFulfillment(browser);
    } finally {
      await browser.close();
    }
    return;
  }

  const nonce = `${Date.now().toString(36)}${Math.random().toString(36).slice(2, 6)}`;
  const adminUsername = `e2ea${nonce}`.slice(0, 20);
  const consumerUsername = `e2eu${nonce}`.slice(0, 20);
  const editedUsername = `${consumerUsername}-edit`;
  const password = `Zm-${nonce}-P`;
  let adminId = null;
  let consumerId = null;
  let adminToken = null;
  let commerceFacts = null;
  let payAuditId = null;
  let payAuditNo = null;
  let ledgerBusinessKey = null;
  let browser;
  let context;
  let failure;

  try {
    browser = await chromium.launch({
      headless: true,
      ...(process.env.PLAYWRIGHT_EXECUTABLE_PATH ? { executablePath: process.env.PLAYWRIGHT_EXECUTABLE_PATH } : {}),
      ...(!process.env.PLAYWRIGHT_EXECUTABLE_PATH && process.platform === 'win32'
        ? { channel: process.env.PLAYWRIGHT_CHANNEL || 'msedge' } : {}),
    });
    context = await browser.newContext({ serviceWorkers: 'block' });
    const page = await context.newPage();
    page.setDefaultTimeout(15000);
    await context.route('**/*', route => {
      const requestUrl = new URL(route.request().url());
      return requestUrl.origin === base.origin ? route.continue() : route.abort();
    });

    const anonymous = await page.request.get(new URL('/api/users/admin/page', base).href);
    assert.equal(anonymous.status(), 401, 'Admin API must reject requests without a JWT');

    const registration = await page.request.post(new URL('/api/users/register', base).href, {
      data: { username: adminUsername, password },
    });
    assert.ok(registration.ok(), `Disposable bootstrap-account registration returned HTTP ${registration.status()}`);
    const registered = await registration.json();
    adminId = Number(registered.id);
    assert.ok(Number.isSafeInteger(adminId) && adminId > 0, 'Registration must return a numeric user ID');

    const ordinaryToken = registered.token;
    const denied = await page.request.get(new URL('/api/users/admin/page', base).href, {
      headers: { authorization: `Bearer ${ordinaryToken}` },
    });
    assert.equal(denied.status(), 403, 'A consumer JWT must not access the platform-admin API');

    const changed = mysql(`UPDATE user SET role=3 WHERE id=${adminId} AND role=1; SELECT ROW_COUNT()`);
    assert.equal(changed, '1', 'Only the newly registered disposable account may be promoted for this test');

    await page.goto(new URL('/login.html', base).href);
    await page.locator('#username').fill(adminUsername);
    await page.locator('#password').fill(password);
    await page.locator('#submit').click();
    await page.waitForURL(/\/users\.html$/);
    await page.getByRole('heading', { name: '用户管理' }).waitFor();
    adminToken = await page.evaluate(() => sessionStorage.getItem('zmall-platform-token'));
    assert.ok(adminToken, 'Platform-admin login must keep the JWT in this browser session');
    const anchorHeaders = { authorization: `Bearer ${adminToken}` };
    const anchorSearch = await page.request.get(new URL(
      '/api/users/admin/page?pageNo=1&pageSize=10&keyword=__account_erasure__', base).href,
    { headers: anchorHeaders });
    assert.ok(anchorSearch.ok(), 'Platform user search must remain available after migration');
    assert.equal(((await anchorSearch.json()).list || []).length, 0,
      'The technical anonymous account anchor must be hidden from platform user management');
    const anchorDelete = await page.request.delete(new URL('/api/users/admin/0', base).href,
      { headers: anchorHeaders });
    assert.equal(anchorDelete.status(), 403, 'The technical anonymous account anchor must not be deletable');

    await page.getByRole('button', { name: '新增用户' }).click();
    const dialog = page.locator('.el-dialog:visible').last();
    await dialog.getByRole('textbox', { name: '用户名' }).fill(consumerUsername);
    await dialog.getByRole('textbox', { name: '登录密码' }).fill(password);
    await dialog.locator('.el-dialog__footer .el-button--primary').click();
    await page.getByText('新增成功', { exact: true }).waitFor();
    const created = await lookupUser(page, consumerUsername);
    assert.ok(created && Number(created.role) === 1, 'Admin UI must create an ordinary consumer');
    consumerId = Number(created.id);

    const search = page.getByPlaceholder('搜索用户名或手机号');
    await search.fill(consumerUsername);
    await search.press('Enter');
    let row = page.locator('tr.el-table__row').filter({ hasText: consumerUsername });
    await row.waitFor({ state: 'visible' });
    await row.getByRole('button', { name: '编辑用户' }).click();
    const editDialog = page.locator('.el-dialog:visible').last();
    await editDialog.getByRole('textbox', { name: '用户名' }).fill(editedUsername);
    await editDialog.locator('.el-dialog__footer .el-button--primary').click();
    await page.getByText('更新成功', { exact: true }).waitFor();
    await search.fill(editedUsername);
    await search.press('Enter');
    row = page.locator('tr.el-table__row').filter({ hasText: editedUsername });
    await row.waitFor({ state: 'visible' });

    commerceFacts = await exerciseBuyerCommerce(browser, editedUsername, password);
    if (replayCheckout) {
      const { key, body } = commerceFacts.checkout;
      const skuId = String(body.details[0].skuId);
      assert.match(key, /^[A-Za-z0-9][A-Za-z0-9._:-]{15,127}$/);
      assert.match(skuId, /^\d{1,20}$/);
      const skuPrice = mysqlDb('hm-item', 'SELECT price FROM sku WHERE id=' + skuId);
      const productPrice = mysqlDb('hm-item', 'SELECT price FROM item WHERE id=' + commerceFacts.itemId);
      assert.notEqual(skuPrice, productPrice, 'Seed a demo SKU with a different price from its product');
      assert.equal(mysqlDb('hm-trade', 'SELECT total_fee FROM \`order\` WHERE id=' + commerceFacts.orderId), skuPrice);
      assert.equal(mysqlDb('hm-trade', 'SELECT CONCAT(sku_id, ":", price) FROM order_detail WHERE order_id=' + commerceFacts.orderId),
        skuId + ':' + skuPrice);
      assert.equal(mysqlDb('hm-trade', `SELECT COUNT(*) FROM checkout_request WHERE user_id=${consumerId} AND request_key='${key}' AND order_id=${commerceFacts.orderId}`), '1');
      assert.equal(mysqlDb('hm-trade', 'SELECT COUNT(*) FROM \`order\` WHERE user_id=' + consumerId), '1',
        'Losing the first response and retrying must create exactly one order');
      const conflict = await context.request.post(new URL('/api/orders', portal).href, {
        headers: { authorization: `Bearer ${commerceFacts.token}`, 'idempotency-key': key },
        data: { ...body, details: [{ ...body.details[0], num: body.details[0].num + 1 }] },
      });
      assert.equal(conflict.status(), 409, 'Changing the order body cannot reuse a committed checkout key');
      console.log('checkout-replay: PASS (same order and SKU price after the first real response was lost)');
    }
    assert.equal(mysql('SELECT COUNT(*) FROM address WHERE user_id=' + consumerId), '1',
      'The live checkout must create a disposable address before erasure');
    assert.equal(mysql('SELECT COUNT(*) FROM user_favorite WHERE user_id=' + consumerId), '1',
      'The live product page must create a disposable favorite before erasure');
    assert.ok(Number(mysql('SELECT COUNT(*) FROM user_browse_history WHERE user_id=' + consumerId)) >= 1,
      'The live product page must create a disposable browse record before erasure');
    assert.equal(mysqlDb('hm-cart', 'SELECT COUNT(*) FROM cart WHERE user_id=' + consumerId), '1',
      'A disposable cart row must exist before erasure');

    // Seed zero-value audit fixtures for the deletion boundary. These are closed/non-charge
    // records linked to the canceled order; the finally block removes only these unique fixtures.
    payAuditNo = (BigInt(Date.now()) * 1000n + BigInt(Math.floor(Math.random() * 1000))).toString();
    payAuditId = (BigInt(mysqlDb('hm-pay', 'SELECT COALESCE(MAX(id), 0) FROM pay_order')) + 1n).toString();
    mysqlDb('hm-pay', `INSERT INTO pay_order
      (id, biz_order_no, pay_order_no, biz_user_id, pay_channel_code, amount, status, result_code,
       result_msg, qr_code_url, expand_json, creater, updater, is_delete)
      VALUES (${payAuditId}, ${commerceFacts.orderId}, ${payAuditNo}, ${consumerId}, 'codex-erasure-e2e', 0, 2,
       'TRADE_CLOSED', 'disposable audit fixture', 'https://invalid.local/e2e-qr.png',
       '{"fixture":"account-erasure-e2e"}', ${consumerId}, ${consumerId}, 0)`);
    assert.match(payAuditId, /^\d{1,20}$/, 'Closed payment audit fixture must use a numeric unique ID');

    ledgerBusinessKey = `codex-account-erasure-e2e-${nonce}`;
    const requestHash = createHash('sha256').update(ledgerBusinessKey).digest('hex');
    mysqlDb('hm-user', `INSERT INTO user_balance_ledger
      (user_id, business_key, operation_type, pay_order_id, amount, delta, before_balance,
       after_balance, request_hash, actor_user_id, correlation_id)
      VALUES (${consumerId}, '${ledgerBusinessKey}', 'OPENING', NULL, 0, 0, 0, 0,
       '${requestHash}', ${consumerId}, '${ledgerBusinessKey}')`);
    assert.equal(mysqlDb('hm-user', `SELECT COUNT(*) FROM user_balance_ledger WHERE business_key='${ledgerBusinessKey}'`), '1',
      'A disposable zero-value balance audit fixture must exist before erasure');

    assert.ok(memoryCounts(consumerId, true).every(count => count >= 1),
      'The disposable consumer must own points in all three AI memory collections before erasure');
    await row.getByRole('button', { name: '冻结' }).click();
    await page.getByText('冻结成功!', { exact: true }).waitFor();
    await row.getByRole('button', { name: '恢复' }).waitFor();
    const frozenRequest = await context.request.get(new URL('/api/addresses', portal).href,
      { headers: { authorization: `Bearer ${commerceFacts.token}` } });
    assert.equal(frozenRequest.status(), 401, 'Freezing must revoke the existing consumer JWT at the gateway');
    await row.getByRole('button', { name: '永久删除用户' }).click();
    const confirm = page.locator('.el-message-box:visible');
    const deletionResponse = page.waitForResponse(response =>
      new URL(response.url()).pathname === `/api/users/admin/${consumerId}` && response.request().method() === 'DELETE');
    await confirm.getByRole('button', { name: '确定' }).click();
    const deleted = await deletionResponse;
    assert.ok(deleted.ok(), `The permanent-delete request must succeed (HTTP ${deleted.status()})`);
    await page.getByText('删除成功!', { exact: true }).waitFor();
    await row.waitFor({ state: 'detached' });

    const remaining = mysql(`SELECT COUNT(*) FROM user WHERE id=${consumerId} AND username='${editedUsername}'`);
    assert.equal(remaining, '0', 'The frozen disposable consumer must be permanently removed');
    assert.equal(erasedUserMarkerExists(consumerId), true,
      'Account erasure must leave a tombstone so delayed AI behavior events cannot recreate its profile');
    assert.deepEqual(memoryCounts(consumerId), [0, 0, 0],
      'The browser-triggered erasure must remove the consumer points from all three AI memory collections');
    assert.ok(commerceFacts && commerceFacts.orderId, 'The disposable buyer order must be recorded for erasure assertions');
    const orderAudit = mysqlDb('hm-trade', `SELECT CONCAT(user_id, ':', status) FROM \`order\` WHERE id=${commerceFacts.orderId}`);
    assert.equal(orderAudit, '0:5', 'Account erasure must retain the canceled order and anonymize its user ID');
    assert.equal(mysqlDb('hm-trade', `SELECT COUNT(*) FROM order_detail WHERE order_id=${commerceFacts.orderId}`), '1',
      'Account erasure must retain the order item snapshot');
    assert.equal(mysqlDb('hm-trade', `SELECT COUNT(*) FROM order_logistics WHERE order_id=${commerceFacts.orderId} AND contact='已注销用户' AND mobile='' AND province='' AND city='' AND town='' AND street='' AND logistics_number='' AND tracking_url IS NULL`), '1',
      'Account erasure must retain logistics while removing recipient identity, destination and tracking data');
    assert.equal(mysql('SELECT COUNT(*) FROM user WHERE id=' + consumerId), '0');
    assert.equal(mysql('SELECT COUNT(*) FROM address WHERE user_id=' + consumerId), '0');
    assert.equal(mysql('SELECT COUNT(*) FROM user_favorite WHERE user_id=' + consumerId), '0');
    assert.equal(mysql('SELECT COUNT(*) FROM user_browse_history WHERE user_id=' + consumerId), '0');
    assert.equal(mysqlDb('hm-cart', 'SELECT COUNT(*) FROM cart WHERE user_id=' + consumerId), '0');
    assert.equal(mysqlDb('hm-pay', `SELECT CONCAT(biz_user_id, ':', creater, ':', updater, ':', status, ':', amount,
      ':', result_code, ':', result_msg IS NULL, ':', qr_code_url IS NULL, ':', expand_json IS NULL)
      FROM pay_order WHERE id=${payAuditId} AND pay_order_no=${payAuditNo}`), '0:0:0:2:0:TRADE_CLOSED:1:1:1',
      'Account erasure must retain the closed payment audit and anonymize account attribution and payload');
    assert.equal(mysqlDb('hm-user', `SELECT CONCAT(user_id, ':', actor_user_id, ':', operation_type, ':', amount,
      ':', delta, ':', before_balance, ':', after_balance, ':', COALESCE(pay_order_id, 0))
      FROM user_balance_ledger WHERE business_key='${ledgerBusinessKey}'`), '0:0:OPENING:0:0:0:0:0',
      'Account erasure must retain and anonymize the balance ledger without changing its financial facts');
    if (verifyFulfillment) await exerciseWalletFulfillment(browser);
    console.log('zmall-admin-live: PASS (real admin auth, CRUD, freeze, buyer flow, retained anonymous order/payment/balance audits)');
  } catch (error) {
    failure = error;
  } finally {
    if (context) {
      const leftoverConsumerId = idForUsername(editedUsername) || idForUsername(consumerUsername);
      if (adminToken && leftoverConsumerId) {
        try {
          const headers = { authorization: `Bearer ${adminToken}` };
          const freeze = await context.request.put(new URL(`/api/users/admin/${leftoverConsumerId}/status?status=0`, base).href, { headers });
          if (!freeze.ok()) throw new Error('freeze request rejected');
          const erase = await context.request.delete(new URL(`/api/users/admin/${leftoverConsumerId}`, base).href, { headers });
          if (!erase.ok()) throw new Error('erasure request rejected');
          if (mysql(`SELECT COUNT(*) FROM user WHERE id=${leftoverConsumerId}`) !== '0') {
            throw new Error('temporary consumer row remains');
          }
        } catch (error) {
          failure ||= new Error(`Application erasure cleanup needs follow-up (${error.name})`);
        }
      }
      await context.close();
    }
    if (browser) await browser.close();
    if (adminId) {
      try {
        revokeAdminToken(adminId);
        if (!revokedAdminTokenExists(adminId)) throw new Error('revocation key was not stored');
      } catch (error) { failure ||= new Error(`Could not revoke the temporary admin session (${error.name})`); }
      try {
        mysql(`DELETE FROM user WHERE id=${adminId} AND username='${adminUsername}'`);
        if (mysql(`SELECT COUNT(*) FROM user WHERE id=${adminId} AND username='${adminUsername}'`) !== '0') {
          throw new Error('temporary admin row remains');
        }
      }
      catch (error) { failure ||= new Error(`Could not remove the temporary admin account (${error.name})`); }
    }
    if (ledgerBusinessKey) {
      try {
        mysqlDb('hm-user', `DELETE FROM user_balance_ledger WHERE business_key='${ledgerBusinessKey}' AND operation_type='OPENING'`);
      } catch (error) { failure ||= new Error(`Could not clean the disposable balance audit fixture (${error.name})`); }
    }
    if (payAuditId && payAuditNo) {
      try {
        mysqlDb('hm-pay', `DELETE FROM pay_order WHERE id=${payAuditId} AND pay_order_no=${payAuditNo} AND pay_channel_code='codex-erasure-e2e'`);
      } catch (error) { failure ||= new Error(`Could not clean the disposable payment audit fixture (${error.name})`); }
    }
  }
  if (failure) throw failure;
}

run().catch(error => {
  // Error messages intentionally omit request bodies, passwords, and bearer tokens.
  console.error(`zmall-admin-live: FAIL (${error.name}: ${error.message})`);
  process.exitCode = 1;
});
