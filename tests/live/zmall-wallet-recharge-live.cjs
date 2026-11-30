// Live workstation acceptance for the simulated wallet recharge flow.
// Creates a uniquely named consumer, simulates a lost HTTP response after the server commits,
// retries the same request, verifies one balance mutation, then removes only its own exact fixtures.
const assert = require('node:assert/strict');
const { execFileSync } = require('node:child_process');
const { chromium } = require('playwright');

const base = new URL(process.env.ZMALL_WALLET_LIVE_URL || 'http://127.0.0.1:18080');
const mysqlContainer = process.env.ZMALL_MYSQL_CONTAINER || 'zmall-mysql-1';
const rechargeAmountFen = 100;

function mysql(sql) {
  return execFileSync('docker', [
    'exec', mysqlContainer, 'sh', '-lc',
    'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --default-character-set=utf8mb4 --protocol=TCP -uroot -N -B hm-user -e "$1"',
    'codex-wallet-recharge', sql,
  ], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] }).trim();
}

function userIdForUsername(username) {
  const result = mysql(`SELECT id FROM user WHERE username='${username}' LIMIT 1`);
  if (!result) return null;
  if (!/^\d+$/.test(result)) throw new Error('Disposable account lookup returned an invalid ID');
  return Number(result);
}

function isLoopback(hostname) {
  return ['127.0.0.1', 'localhost', '[::1]'].includes(hostname);
}

async function run() {
  assert.equal(process.env.ZMALL_WALLET_LIVE_WRITE, '1',
    'Set ZMALL_WALLET_LIVE_WRITE=1 to enable this local simulated-wallet acceptance test');
  assert.ok(isLoopback(base.hostname), 'Refusing to send test credentials or writes to a non-loopback host');
  assert.equal(base.protocol, 'http:', 'This test expects the local workstation HTTP endpoint');

  const nonce = `${Date.now().toString(36)}${Math.random().toString(36).slice(2, 7)}`;
  const username = `e2ew${nonce}`.slice(0, 20);
  const password = `Zm-${nonce}-P`;
  let userId = null;
  let browser;
  let context;
  let page;
  let failure;
  let rechargeKey = null;
  const observedRequests = [];
  const observedResponses = [];

  try {
    const helperResponse = await fetch(new URL('/shared/wallet-recharge.js', base));
    assert.equal(helperResponse.status, 200,
      `The Portal must serve the shared wallet helper (HTTP ${helperResponse.status})`);
    assert.match(await helperResponse.text(), /ZMWalletRecharge/,
      'The Portal shared helper must expose the recharge idempotency API');

    const registration = await fetch(new URL('/api/users/register', base), {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ username, password }),
    });
    assert.equal(registration.status, 200,
      `Disposable account registration returned HTTP ${registration.status}`);
    const registered = await registration.json();
    userId = Number(registered.id);
    assert.ok(Number.isSafeInteger(userId) && userId > 0, 'Registration must return a numeric user ID');
    assert.equal(typeof registered.token, 'string', 'Registration must issue a test-session token');

    browser = await chromium.launch({
      headless: true,
      ...(process.env.PLAYWRIGHT_EXECUTABLE_PATH
        ? { executablePath: process.env.PLAYWRIGHT_EXECUTABLE_PATH }
        : {}),
    });
    context = await browser.newContext({ serviceWorkers: 'block' });
    await context.addInitScript(session => {
      if (location.origin !== session.origin) return;
      localStorage.setItem('token', session.token);
      localStorage.setItem('user-info', JSON.stringify({
        id: session.userId,
        userId: session.userId,
        username: session.username,
        role: 1,
      }));
    }, { origin: base.origin, token: registered.token, userId, username });
    await context.route('**/*', route => {
      const requestUrl = new URL(route.request().url());
      return requestUrl.origin === base.origin ? route.continue() : route.abort();
    });

    page = await context.newPage();
    page.setDefaultTimeout(15000);
    const attempts = [];
    let firstCommittedStatus = null;
    let firstRequestIntercepted = false;
    const rechargeRoute = '**/api/users/recharge';
    page.on('request', request => {
      observedRequests.push(new URL(request.url()).pathname);
      if (request.method() === 'POST' && new URL(request.url()).pathname === '/api/users/recharge') {
        attempts.push(request.postDataJSON());
      }
    });
    page.on('response', response => observedResponses.push({
      path: new URL(response.url()).pathname,
      status: response.status(),
    }));
    await page.route(rechargeRoute, async route => {
      if (firstRequestIntercepted) return route.continue();
      firstRequestIntercepted = true;
      const response = await route.fetch();
      firstCommittedStatus = response.status();
      await route.abort('failed');
    });

    await page.goto(new URL('/profile.html', base).href);
    await page.locator('#account-info .info-form').waitFor();
    assert.match(await page.locator('#account-info .info-form').innerText(), new RegExp(username));
    await page.locator('#recharge-amount').fill('1');
    await page.getByRole('button', { name: '立即充值' }).click();
    await page.locator('#account-wallet .msg[role="status"]').filter({ hasText: '充值失败' }).waitFor();
    assert.equal(firstCommittedStatus, 200,
      'The server must commit the first recharge before the browser loses its response');
    assert.equal(attempts.length, 1);
    assert.equal(attempts[0].amount, rechargeAmountFen);
    rechargeKey = attempts[0].rechargeKey;
    assert.match(rechargeKey || '', /^[A-Za-z0-9:_-]{1,80}$/, 'The browser must send a valid stable key');
    assert.deepEqual(await page.evaluate(id => window.ZMWalletRecharge.read(id), userId), {
      amount: rechargeAmountFen,
      key: rechargeKey,
    }, 'An ambiguous response must retain the pending request key in browser storage');

    await page.unroute(rechargeRoute);
    const successResponsePromise = page.waitForResponse(response =>
      response.url().includes('/api/users/recharge') && response.request().method() === 'POST');
    await page.getByRole('button', { name: '立即充值' }).click();
    await page.locator('#account-wallet .msg[role="status"]').filter({ hasText: '充值成功！' }).waitFor();
    const successResponse = await successResponsePromise;
    assert.equal(attempts.length, 2, 'The browser must retry the recharge exactly once');
    assert.deepEqual(attempts[1], attempts[0], 'The retry must preserve amount and idempotency key');
    assert.equal(successResponse.status(), 200, 'The idempotent retry must return success');
    assert.equal(await page.evaluate(id => window.ZMWalletRecharge.read(id), userId), null,
      'A confirmed retry must clear the pending key');

    const meResponse = await page.request.get(new URL('/api/users/me', base).href, {
      headers: { authorization: `Bearer ${registered.token}` },
    });
    assert.equal(meResponse.status(), 200, 'The registered user profile must remain readable');
    const me = await meResponse.json();
    assert.equal(Number(me.balance), rechargeAmountFen,
      'Both HTTP attempts must produce exactly one wallet credit');

    const businessKey = `sim-recharge:${userId}:${rechargeKey}`;
    const ledger = mysql(`SELECT CONCAT(operation_type, ':', amount, ':', delta, ':', before_balance, ':', after_balance) `
      + `FROM user_balance_ledger WHERE user_id=${userId} AND business_key='${businessKey}'`);
    assert.equal(ledger, 'RECHARGE:100:100:0:100',
      'The database must contain exactly one successful recharge fact for the stable business key');
    assert.equal(mysql(`SELECT COUNT(*) FROM user_balance_ledger WHERE user_id=${userId} `
      + `AND business_key='${businessKey}'`), '1');
    console.log('zmall-wallet-recharge-live: PASS (real profile page, committed-but-lost response, idempotent retry, one ledger credit)');
  } catch (error) {
    failure = error;
    if (page && !page.isClosed()) {
      const walletMessages = await page.locator('#account-wallet .msg[role="status"]').allInnerTexts().catch(() => []);
      const currentPath = new URL(page.url()).pathname;
      console.error(`diagnostic: path=${currentPath}; walletMessages=${JSON.stringify(walletMessages)}; requests=${JSON.stringify(observedRequests)}; responses=${JSON.stringify(observedResponses)}`);
    }
  } finally {
    if (userId && !rechargeKey && page) {
      rechargeKey = await page.evaluate(id => {
        try { return window.ZMWalletRecharge.read(id)?.key || null; } catch (_) { return null; }
      }, userId).catch(() => null);
    }
    if (context) await context.close().catch(() => {});
    if (browser) await browser.close().catch(() => {});
    if (userId) {
      const usernameRow = mysql(`SELECT username FROM user WHERE id=${userId}`);
      const balance = mysql(`SELECT balance FROM user WHERE id=${userId}`);
      const ledgerRows = mysql(`SELECT CONCAT(business_key, '|', operation_type, ':', amount, ':', delta, ':', before_balance, ':', after_balance) `
        + `FROM user_balance_ledger WHERE user_id=${userId} ORDER BY id`).split(/\r?\n/).filter(Boolean);
      let businessKey = rechargeKey ? `sim-recharge:${userId}:${rechargeKey}` : null;
      if (!businessKey && ledgerRows.length === 1) {
        const match = ledgerRows[0].match(new RegExp(`^(sim-recharge:${userId}:[A-Za-z0-9:_-]{1,80})\\|RECHARGE:100:100:0:100$`));
        if (match) businessKey = match[1];
      }
      const expectedLedger = `sim-recharge:${userId}:${rechargeKey || ''}`;
      const ledger = businessKey
        ? mysql(`SELECT CONCAT(operation_type, ':', amount, ':', delta, ':', before_balance, ':', after_balance) `
          + `FROM user_balance_ledger WHERE user_id=${userId} AND business_key='${businessKey}'`)
        : '';
      if (usernameRow && usernameRow !== username) {
        failure ||= new Error('Refusing cleanup because the test account identity changed');
      } else if (balance === String(rechargeAmountFen) && ledgerRows.length === 1
          && ledger === 'RECHARGE:100:100:0:100'
          && businessKey.startsWith(`sim-recharge:${userId}:`)
          && (businessKey === expectedLedger || !rechargeKey)) {
        const removed = mysql(`DELETE FROM user_balance_ledger WHERE user_id=${userId} `
          + `AND business_key='${businessKey}' AND operation_type='RECHARGE' AND amount=100 AND delta=100 `
          + `AND before_balance=0 AND after_balance=100; SELECT ROW_COUNT()`);
        if (removed !== '1') failure ||= new Error('Could not remove the exact disposable recharge ledger');
        const userRemoved = mysql(`DELETE FROM user WHERE id=${userId} AND username='${username}' AND balance=100; SELECT ROW_COUNT()`);
        if (userRemoved !== '1') failure ||= new Error('Could not remove the exact disposable test account');
      } else if (balance === '0' && ledgerRows.length === 0) {
        const userRemoved = mysql(`DELETE FROM user WHERE id=${userId} AND username='${username}' AND balance=0; SELECT ROW_COUNT()`);
        if (userRemoved !== '1') failure ||= new Error('Could not remove the exact unused test account');
      } else if (usernameRow) {
        failure ||= new Error('Test data differs from the expected disposable account; cleanup refused');
      }
      if (mysql(`SELECT COUNT(*) FROM user WHERE id=${userId} AND username='${username}'`) !== '0') {
        failure ||= new Error('Disposable test account remains after cleanup');
      }
    }
  }
  if (failure) throw failure;
}

run().catch(error => {
  // Keep generated passwords, bearer tokens, and request bodies out of console output.
  console.error(`zmall-wallet-recharge-live: FAIL (${error.name}: ${error.message})`);
  process.exitCode = 1;
});
