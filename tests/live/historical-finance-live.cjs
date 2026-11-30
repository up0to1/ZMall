const assert = require('node:assert/strict');
const { execFileSync } = require('node:child_process');
const { readFileSync } = require('node:fs');
const path = require('node:path');
const { chromium } = require('playwright');

const root = path.resolve(__dirname, '../..');
const cases = JSON.parse(readFileSync(path.join(root,
  'deploy/backups/legacy-diff-20261027-2061b95f/private-exceptions.json'), 'utf8')).exceptions;

function keys(table, kind, count) {
  const ids = cases.filter(c => c.database === 'hm-user' && c.comparison === 'desktop_vs_docker_snapshot'
    && c.table === table && c.kind === kind).map(c => Number(c.primary_key.id));
  assert.equal(new Set(ids).size, count);
  assert.equal(ids.length, count);
  assert(ids.every(id => Number.isSafeInteger(id) && id > 0));
  return ids;
}

function snapshot() {
  const [account] = keys('ai_credits_account', 'conflicting', 1);
  const missing = keys('ai_credits_recharge', 'left_only', 2);
  const sql = `START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY;
    SELECT JSON_OBJECT('userId',a.user_id,'wallet',u.balance,'free',a.free_credits,'paid',a.paid_credits,
      'giftReceived',a.first_gift_received,'consumed',a.total_consumed,'rolledBack',a.total_rolled_back,
      'recharged',a.total_recharged,'successCredits',(SELECT COALESCE(SUM(credits),0) FROM ai_credits_recharge
        WHERE user_id=a.user_id AND status=1))
      FROM ai_credits_account a JOIN user u ON u.id=a.user_id WHERE a.id=${account};
    ${missing.map(id => 'SELECT COUNT(*) FROM ai_credits_recharge WHERE id=' + id + ';').join('\n')}
    ROLLBACK;`;
  const lines = execFileSync('docker', ['exec','-i','zmall-mysql-1','sh','-c',
    'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot --batch --skip-column-names hm-user'],
    {input:sql, encoding:'utf8'}).trim().split(/\r?\n/);
  assert.equal(lines.length, 3);
  return {account: JSON.parse(lines[0]), missing: lines.slice(1).map(Number)};
}

async function run() {
  const before = snapshot();
  assert.equal(before.account.giftReceived, 1, 'Balance GET can issue a first gift; existing grant required');
  assert.equal(before.account.recharged, before.account.successCredits);
  assert.deepEqual(before.missing,[0,0]);
  const browser = await chromium.launch({channel:'msedge'});
  try {
    const page = await browser.newPage({baseURL:'http://localhost:18080'});
    await page.goto('/login.html');
    await page.locator('#login-username').fill(process.env.ZMALL_LOGIN_USER);
    await page.locator('#login-password').fill(process.env.ZMALL_LOGIN_PASSWORD);
    await page.getByRole('button',{name:'登录',exact:true}).click();
    await page.waitForURL('http://localhost:18080/');
    const identity = await page.evaluate(() => util.store.get('user-info').userId);
    assert.equal(Number(identity), before.account.userId, 'Login must own the historical exception account');
    const pending = page.waitForResponse(r => r.request().method()==='GET'
      && new URL(r.url()).pathname === '/api/credits/balance/' + identity);
    await page.goto('/outfit-agent.html');
    const response = await pending;
    assert.equal(response.status(),200);
    const data = await response.json();
    assert.equal(Number(data.userId),before.account.userId);
    assert(Number.isSafeInteger(data.balance) && data.balance >= 0);
    assert.equal(data.balance,data.paidBalance + data.freeBalance);
    assert.equal(data.freeBalance,before.account.free,'Available gift credits differ from the reconciled account');
    assert.equal(data.paidBalance,before.account.paid);
    assert.equal(data.walletBalance,before.account.wallet);
    const display = page.locator('.credits-text');
    await page.waitForFunction(expected => document.querySelector('.credits-text')?.innerText.trim() === expected,
      '余额：' + data.balance + ' credits');
    assert(await display.isVisible());
    assert.deepEqual(snapshot(),before,'Historical accounting findings changed during browser verification');
    console.log(JSON.stringify({pageCredits:data.balance,apiFree:data.freeBalance,dbFree:before.account.free,
      paid:data.paidBalance,successfulRechargeCredits:before.account.successCredits,
      targetMatchesBySourcePrimaryKey:before.missing,accountingSnapshotUnchanged:true}));
  } finally { await browser.close(); }
}
run().catch(e=>{console.error(e.message);process.exitCode=1;});
