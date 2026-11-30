// This check creates and erases one disposable consumer in the local workstation stack.
const assert = require('node:assert/strict');
const { execFileSync } = require('node:child_process');
const { createHash, randomUUID } = require('node:crypto');
const { chromium } = require('playwright');

const portal = 'http://127.0.0.1:18080';
const platform = 'http://127.0.0.1:18081';
const mallwork = 'http://localhost:5174';
const docker = args => execFileSync('docker', args, { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] }).trim();
const mysql = sql => docker(['exec', 'zmall-mysql-1', 'sh', '-c',
  'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -N -B -uroot hm-user -e "$1"', 'zmall-acceptance', sql]);

async function register(request, username, password) {
  const response = await request.post(`${portal}/api/users/register`, { data: { username, password } });
  assert.equal(response.status(), 200, 'Synthetic registration');
  const account = await response.json();
  assert.match(String(account.id), /^[1-9]\d{0,14}$/);
  return account;
}

async function delegatedLogin(browser, username, password) {
  const context = await browser.newContext({ serviceWorkers: 'block' });
  let step = 'open login';
  try {
    const page = await context.newPage();
    await context.route('**/*', route => {
      const { origin, pathname } = new URL(route.request().url());
      const method = route.request().method();
      const sessionWrite = method === 'POST' && ['/auth/v1/login', '/auth/v1/logout'].includes(pathname);
      return origin === mallwork && (method === 'GET' || sessionWrite) ? route.continue() : route.abort();
    });
    page.setDefaultTimeout(12000);
    await page.goto(`${mallwork}/`);
    await page.getByRole('button', { name: '前台用户登录', exact: true }).click();
    await page.locator('input[name="username"]').fill(username);
    await page.locator('input[name="password"]').fill(password);
    step = 'submit delegated login';
    const login = page.waitForResponse(r => new URL(r.url()).pathname === '/auth/v1/login' && r.request().method() === 'POST');
    await page.getByRole('button', { name: '登录并继续' }).click();
    assert.equal((await login).status(), 200, 'Mall Work delegated login');
    await page.getByRole('button', { name: '退出当前设备' }).waitFor();
    await page.locator('textarea').first().waitFor();
    step = 'preferences';
    const prefs = page.waitForResponse(r => new URL(r.url()).pathname === '/commerce/preferences' && r.request().method() === 'GET');
    await page.getByRole('button', { name: '长期偏好' }).first().click();
    const response = await prefs;
    assert.equal(response.status(), 200, 'Mall Work preferences');
    assert.ok(Array.isArray((await response.json()).preferences));
    await page.getByRole('region', { name: '长期偏好' }).waitFor();
    step = 'logout';
    await page.getByRole('button', { name: '退出当前设备' }).click();
    await page.getByRole('button', { name: '前台用户登录' }).waitFor();
    console.log('Mall Work delegated login, preferences and logout PASS');
  } catch (error) {
    throw new Error(`${step}: ${error.message.split('\n')[0]}`);
  } finally {
    await context.close();
  }
}

async function run() {
  assert.equal(process.env.ZMALL_FORMAL_ERASURE_WRITE, '1');
  const mysqlIdentity = docker(['inspect', '--format', '{{index .Config.Labels "com.docker.compose.project"}} {{range .Mounts}}{{if eq .Destination "/var/lib/mysql"}}{{.Name}}{{end}}{{end}}', 'zmall-mysql-1']);
  assert.equal(mysqlIdentity, 'zmall zmall_mysql-data');
  const ports = JSON.parse(docker(['inspect', '--format', '{{json .NetworkSettings.Ports}}', 'zmall-portal-1']));
  for (const port of ['18080', '18081']) {
    assert.ok(ports[`${port}/tcp`]?.some(binding => binding.HostIp === '127.0.0.1' && binding.HostPort === port));
  }
  const marker = randomUUID().replaceAll('-', '').slice(0, 10);
  const username = `eraseu${marker}`;
  const adminName = `erasea${marker}`;
  const password = `Zm-${marker}-7`;
  const browser = await chromium.launch({ executablePath: process.env.PLAYWRIGHT_EXECUTABLE_PATH });
  let adminId;
  let consumerId;
  let phase = 'registration';
  try {
    const context = await browser.newContext({ serviceWorkers: 'block' });
    const consumer = await register(context.request, username, password);
    consumerId = String(consumer.id);
    phase = 'Mall Work';
    let delegatedFailure;
    try { await delegatedLogin(browser, username, password); }
    catch (error) { delegatedFailure = error; console.error(`Mall Work: ${error.name}: ${error.message.split('\n')[0]}`); }
    phase = 'platform login';
    const admin = await register(context.request, adminName, password);
    adminId = String(admin.id);
    assert.equal(mysql(`UPDATE user SET role=3 WHERE id=${adminId} AND username='${adminName}' AND role=1; SELECT ROW_COUNT()`), '1');
    const page = await context.newPage();
    await page.goto(`${platform}/login.html`);
    await page.locator('#username').fill(adminName);
    await page.locator('#password').fill(password);
    await page.locator('#submit').click();
    await page.waitForURL(/\/users\.html$/);
    if (process.env.ZMALL_VERIFY_FORMAL_GOVERNANCE === '1') {
      phase = 'formal shop governance';
      const shopList = page.waitForResponse(response => new URL(response.url()).pathname === '/api/shop/admin/shops');
      await page.goto(`${platform}/governance.html`);
      assert.equal((await shopList).status(), 200, 'Formal shop governance API');
      await page.getByRole('heading', { name: '商家与入驻审核' }).waitFor();
      await page.goto(`${platform}/users.html`);
      console.log('Formal platform shop governance PASS');
    }
    phase = 'consumer freeze and erasure';
    const fixtureId = String(BigInt(Date.now()) * 1000n + BigInt(parseInt(marker.slice(0, 4), 16) % 1000));
    const ledgerKey = `formal-erasure-${marker}`;
    const hash = createHash('sha256').update(ledgerKey).digest('hex');
    mysql(`INSERT INTO address (user_id,province,city,town,street,contact,mobile,is_default)
      VALUES (${consumerId},'Test','Test','Test','Synthetic','Synthetic','13900009900',1);
      INSERT INTO \`hm-trade\`.\`order\` (id,total_fee,payment_type,user_id,status,close_time)
      VALUES (${fixtureId},0,3,${consumerId},5,NOW());
      INSERT INTO \`hm-trade\`.order_logistics (order_id,contact,mobile,province,city,town,street)
      VALUES (${fixtureId},'Synthetic','13900009900','Test','Test','Test','Synthetic');
      INSERT INTO \`hm-pay\`.pay_order (id,biz_order_no,pay_order_no,biz_user_id,pay_channel_code,amount,status,creater,updater,is_delete)
      VALUES (${fixtureId},${fixtureId},${fixtureId},${consumerId},'formal-erasure-fixture',0,2,${consumerId},${consumerId},0);
      INSERT INTO user_balance_ledger (user_id,business_key,operation_type,amount,delta,before_balance,after_balance,request_hash,actor_user_id,correlation_id)
      VALUES (${consumerId},'${ledgerKey}','OPENING',0,0,0,0,'${hash}',${consumerId},'${ledgerKey}');`);
    const search = page.getByPlaceholder('搜索用户名或手机号');
    await search.fill(username);
    await search.press('Enter');
    const row = page.getByRole('row').filter({ hasText: username });
    await row.getByRole('button', { name: '冻结', exact: true }).click();
    await row.getByRole('button', { name: '恢复', exact: true }).waitFor();
    await row.getByRole('button', { name: '永久删除用户', exact: true }).click();
    const deletion = page.waitForResponse(r => new URL(r.url()).pathname === `/api/users/admin/${consumerId}` && r.request().method() === 'DELETE');
    await page.locator('.el-message-box:visible').getByRole('button', { name: '确定', exact: true }).click();
    assert.equal((await deletion).status(), 200, 'Formal consumer erasure');
    await row.waitFor({ state: 'detached' });
    assert.equal(mysql(`SELECT COUNT(*) FROM user WHERE id=${consumerId} AND username='${username}'`), '0');
    assert.equal(mysql(`SELECT COUNT(*) FROM address WHERE user_id=${consumerId}`), '0');
    assert.equal(mysql(`SELECT CONCAT(user_id,':',status) FROM \`hm-trade\`.\`order\` WHERE id=${fixtureId}`), '0:5');
    assert.equal(mysql(`SELECT COUNT(*) FROM \`hm-trade\`.order_logistics WHERE order_id=${fixtureId} AND mobile='' AND street=''`), '1');
    assert.equal(mysql(`SELECT CONCAT(biz_user_id,':',creater,':',updater,':',amount) FROM \`hm-pay\`.pay_order WHERE id=${fixtureId}`), '0:0:0:0');
    assert.equal(mysql(`SELECT CONCAT(user_id,':',actor_user_id,':',amount) FROM user_balance_ledger WHERE business_key='${ledgerKey}'`), '0:0:0');
    const login = await context.request.post(`${portal}/api/users/login`, { data: { username, password } });
    assert.ok(!login.ok(), 'The erased consumer cannot log in');
    console.log('Formal ZMall freeze, erasure and anonymized order/payment/ledger PASS');
    if (delegatedFailure) throw new Error('Mall Work delegated workflow did not pass');
  } catch (error) {
    throw new Error(`${phase}: ${error.message.split('\n')[0]}`);
  } finally {
    if (adminId) {
      mysql(`UPDATE user SET role=1,status=0 WHERE id=${adminId} AND username='${adminName}' AND role=3`);
    }
    if (consumerId) {
      // If the workflow failed, leave an inert fixture for a direct retry instead of bypassing erasure.
      mysql(`UPDATE user SET status=0 WHERE id=${consumerId} AND username='${username}' AND role=1`);
    }
    await browser.close();
  }
}

run().catch(error => { console.error(error.message); process.exitCode = 1; });
