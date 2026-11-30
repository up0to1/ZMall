// Run only against the isolated zmall-test fixture stack with two dedicated SKU products.
const assert = require('node:assert/strict');
const { randomUUID } = require('node:crypto');
const { execFileSync } = require('node:child_process');
const { setTimeout: delay } = require('node:timers/promises');
const { chromium } = require('playwright');

const base = 'http://127.0.0.1:28080';
const header = token => ({ authorization: `Bearer ${token}` });
const docker = args => execFileSync('docker', args, { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] }).trim();
const sql = query => docker(['exec', 'zmall-test-full-mysql-1', 'sh', '-c',
  'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -N -B -uroot -e "$1"', 'zmall-acceptance', query]);
const id = value => {
  const text = String(value);
  assert.match(text, /^[1-9]\d{0,19}$/);
  return text;
};
async function expectStatus(response, description) {
  assert.ok(response.ok(), `${description} HTTP ${response.status()}`);
  return response;
}
async function eventually(read, isComplete, description) {
  for (let i = 0; i < 60; i++) {
    const value = await read();
    if (isComplete(value)) return value;
    await delay(500);
  }
  throw new Error(`${description} did not complete`);
}

async function run() {
  const stack = docker(['inspect', '--format', '{{index .Config.Labels "com.docker.compose.project"}} {{range .Mounts}}{{if eq .Destination "/var/lib/mysql"}}{{.Name}}{{end}}{{end}}', 'zmall-test-full-mysql-1']);
  assert.equal(stack, 'zmall-test zmall-test_full-mysql-data');
  const nginx = JSON.parse(docker(['inspect', '--format', '{{json .NetworkSettings.Ports}}', 'zmall-test-full-nginx-1']));
  assert.ok(nginx['18080/tcp']?.some(p => p.HostIp === '127.0.0.1' && p.HostPort === '28080'));
  const first = id(process.env.ZMALL_LAB_PRODUCT_ONE);
  const second = id(process.env.ZMALL_LAB_PRODUCT_TWO);
  const merchantId = id(process.env.ZMALL_LAB_MERCHANT_ID);
  const merchantToken = process.env.ZMALL_LAB_MERCHANT_ONE;
  const otherToken = process.env.ZMALL_LAB_MERCHANT_TWO;
  const password = process.env.ZMALL_LAB_BUYER_PASSWORD;
  const username = process.env.ZMALL_LAB_BUYER_NAME;
  const buyerId = id(process.env.ZMALL_LAB_BUYER_ID);
  assert.ok(merchantToken && otherToken && password && /^govc[a-f0-9]{9}$/.test(username));
  const addressId = id(sql(`SELECT id FROM \`hm-user\`.address WHERE user_id=${buyerId} AND is_default=1`));
  const balance = () => Number(sql(`SELECT balance FROM \`hm-user\`.user WHERE id=${buyerId} AND username='${username}'`));
  const stock = sku => Number(sql(`SELECT stock FROM \`hm-item\`.sku WHERE id=${sku}`));
  const beforeBalance = balance();
  const beforeFirst = stock(first);
  const beforeSecond = stock(second);
  assert.ok(beforeBalance >= 300 && beforeFirst > 0 && beforeSecond > 0);

  const browser = await chromium.launch({ executablePath: process.env.PLAYWRIGHT_EXECUTABLE_PATH });
  try {
    const context = await browser.newContext({ serviceWorkers: 'block' });
    await context.route('**/*', route => new URL(route.request().url()).origin === base ? route.continue() : route.abort());
    const page = await context.newPage();
    page.setDefaultTimeout(15000);
    const request = context.request;
    const login = await expectStatus(await request.post(`${base}/api/users/login`, { data: { username, password } }), 'Buyer login');
    const { token, ...buyer } = await login.json();
    assert.equal(String(buyer.id), buyerId, 'Buyer session belongs to the isolated fixture');
    await context.addInitScript(({ token, buyer }) => {
      localStorage.setItem('token', token);
      localStorage.setItem('user-info', JSON.stringify(buyer));
    }, { token, buyer });
    const checkout = await expectStatus(await request.post(`${base}/api/orders`, {
      headers: { ...header(token), 'Idempotency-Key': randomUUID() },
      data: { addressId, paymentType: 3, details: [first, second].map(item => ({ itemId: item, skuId: item, num: 1 })) },
    }), 'Two-store SKU checkout');
    const orderId = id((await checkout.text()).replace(/^"|"$/g, ''));
    assert.equal(sql(`SELECT inventory_mode FROM \`hm-trade\`.\`order\` WHERE id=${orderId}`), 'SKU', 'Checkout records SKU mode');
    assert.equal(stock(first), beforeFirst - 1, 'Checkout deducts first SKU');
    assert.equal(stock(second), beforeSecond - 1, 'Checkout deducts second SKU');
    console.log('Two-store SKU checkout and inventory deduction PASS');
    const paymentPrepared = page.waitForResponse(r => new URL(r.url()).pathname === '/api/pay-orders' && r.request().method() === 'POST');
    await page.goto(`${base}/pay.html?id=${orderId}`);
    await expectStatus(await paymentPrepared, 'Prepare wallet payment');
    await page.locator('#payPassword').fill(password);
    const payment = page.waitForResponse(r => /^\/api\/pay-orders\/\d+$/.test(new URL(r.url()).pathname) && r.request().method() === 'POST');
    await page.getByRole('button', { name: '确认余额支付' }).click();
    await expectStatus(await payment, 'Real wallet debit');
    await eventually(balance, value => value === beforeBalance - 300, 'Wallet debit');
    console.log('Browser wallet debit PASS');
    const packagesUrl = `${base}/api/orders/${orderId}/packages`;
    const packages = await eventually(async () => (await expectStatus(await request.get(packagesUrl, { headers: header(token) }), 'Buyer packages')).json(),
      rows => rows.length === 2 && rows.every(row => row.status === 2), 'Payment notification for both packages');
    const own = packages.find(row => String(row.merchantId) === merchantId);
    const other = packages.find(row => String(row.merchantId) !== merchantId);
    assert.ok(own && other);
    assert.equal(Number(own.paidAmount), 100, 'First package allocation');
    assert.equal(Number(other.paidAmount), 200, 'Second package allocation');
    const merchantPath = `${base}/api/orders/merchant/${orderId}`;
    const ownPath = `${merchantPath}/packages/${id(own.id)}`;
    const otherPath = `${merchantPath}/packages/${id(other.id)}`;
    const ownBuyerPath = `${packagesUrl}/${id(own.id)}`;
    const shipment = { logisticsCompany: 'Acceptance', logisticsNumber: 'ISOLATED-FIXTURE' };
    const put = (url, session, data) => request.put(url, { headers: header(session), data });
    assert.equal((await put(`${otherPath}/ship`, merchantToken, shipment)).status(), 403, 'Merchant cannot ship another store package');
    await expectStatus(await put(`${ownPath}/ship`, merchantToken, shipment), 'Ship first package');
    await expectStatus(await put(`${ownBuyerPath}/return`, token), 'Apply return for first package');
    await expectStatus(await put(`${ownPath}/approve-return`, merchantToken), 'Approve and refund first package');
    await expectStatus(await put(`${ownPath}/approve-return`, merchantToken), 'Retry first package refund');
    assert.equal(balance(), beforeBalance - 200, 'Only the first package is refunded');
    assert.equal(stock(first), beforeFirst - 1, 'Refund must not restock before physical receipt');
    const detail = await expectStatus(await request.get(merchantPath, { headers: header(merchantToken) }), 'Merchant order detail');
    const lines = (await detail.json()).returnReceiptLines;
    assert.equal(lines.length, 1, 'Merchant sees just their own approved SKU return');
    const receiptBody = `{"lines":[{"orderDetailId":${id(lines[0].orderDetailId)},"quantity":1}]}`;
    const receiptKey = randomUUID();
    const receipt = () => request.post(`${merchantPath}/return-receipts`, {
      headers: { ...header(merchantToken), 'Idempotency-Key': receiptKey, 'Content-Type': 'application/json' }, data: receiptBody,
    });
    const firstReceipt = await (await expectStatus(await receipt(), 'Register physical return')).json();
    const replay = await (await expectStatus(await receipt(), 'Replay physical return receipt')).json();
    assert.equal(replay.receiptId, firstReceipt.receiptId, 'Receipt retry is idempotent');
    await eventually(() => stock(first), value => value === beforeFirst, 'First package SKU restoration');
    assert.equal(stock(second), beforeSecond - 1, 'Unrelated SKU is not restocked');
    await expectStatus(await put(`${otherPath}/ship`, otherToken, shipment), 'Ship unaffected second package');
    await expectStatus(await put(`${packagesUrl}/${id(other.id)}/confirm`, token), 'Receive unaffected second package');
    assert.equal(sql(`SELECT status FROM \`hm-trade\`.\`order\` WHERE id=${orderId}`), '4', 'Order closes after the other package is received');
    assert.equal(balance(), beforeBalance - 200, 'Receipt did not issue a second refund');
    await page.goto(`${base}/order.html`);
    const displayedOrder = page.locator('.order-card').filter({ hasText: orderId });
    const displayedPackages = displayedOrder.getByRole('region', { name: '店铺包裹' });
    await displayedPackages.getByText('状态：已退款', { exact: true }).waitFor();
    await displayedPackages.getByText('状态：已收货', { exact: true }).waitFor();
    console.log('Two-store real wallet payment, one partial refund and idempotent physical SKU restock PASS');

    const legacyOrder = id(BigInt(Date.now()) * 1000n + 731n);
    sql(`INSERT INTO \`hm-trade\`.\`order\` (id,total_fee,payment_type,user_id,status,inventory_mode)
        VALUES (${legacyOrder},100,3,${buyerId},1,'LEGACY');
        INSERT INTO \`hm-trade\`.order_detail (order_id,item_id,num,name,price,merchant_id)
        VALUES (${legacyOrder},${first},1,'Legacy fixture',100,${merchantId});`);
    const cancel = () => request.put(`${base}/api/orders/${legacyOrder}/cancel`, { headers: header(token) });
    const legacyPackages = () => request.get(`${base}/api/orders/${legacyOrder}/packages`, { headers: header(token) });
    await expectStatus(await legacyPackages(), 'Read pre-cutover order before cancelling');
    await expectStatus(await cancel(), 'Cancel pre-cutover order in SKU mode');
    await expectStatus(await legacyPackages(), 'Read pre-cutover order after cancelling');
    await expectStatus(await cancel(), 'Repeat pre-cutover cancellation');
    assert.equal(sql(`SELECT status FROM \`hm-trade\`.\`order\` WHERE id=${legacyOrder}`), '5');
    assert.equal(sql(`SELECT CONCAT(COUNT(*),':',SUM(quantity),':',MIN(item_id))
      FROM \`hm-trade\`.legacy_stock_release WHERE order_id=${legacyOrder}`), `1:1:${first}`);
    assert.equal(stock(first), beforeFirst, 'Legacy SPU release must not inflate available SKU stock');
    assert.equal(sql(`SELECT COUNT(*) FROM \`hm-trade\`.sku_order_inventory WHERE order_id=${legacyOrder}`), '0');
    console.log('Legacy cancellation in SKU mode released one SPU unit exactly once without guessing a SKU PASS');
  } finally {
    await browser.close();
  }
}

run().catch(error => { console.error(error.message.split('\n')[0]); process.exitCode = 1; });
