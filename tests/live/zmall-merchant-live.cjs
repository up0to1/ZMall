// Merchant workbench acceptance against the disposable full test stack.
const assert = require('node:assert/strict');
const { execFileSync } = require('node:child_process');
const { randomBytes } = require('node:crypto');
const { chromium, expect } = require('@playwright/test');

const base = new URL(process.env.ZMALL_WORKBENCH_LIVE_URL || 'http://127.0.0.1:28082');
const testAddresses = process.env.ZMALL_MERCHANT_LIVE_ADDRESS_WRITE === '1';
const testGoodsEdit = process.env.ZMALL_MERCHANT_LIVE_GOODS_EDIT === '1';
const testInventory = process.env.ZMALL_MERCHANT_LIVE_INVENTORY_WRITE === '1';
const testSkuStock = process.env.ZMALL_MERCHANT_LIVE_SKU_STOCK === '1';
const testAllocation = process.env.ZMALL_MERCHANT_LIVE_ALLOCATION === '1';
const testSocial = process.env.ZMALL_MERCHANT_LIVE_SOCIAL_WRITE === '1';
const testCoupons = process.env.ZMALL_MERCHANT_LIVE_COUPON_WRITE === '1';
const testSeckill = process.env.ZMALL_MERCHANT_LIVE_SECKILL_WRITE === '1';
const testSeckillPreheat = process.env.ZMALL_MERCHANT_LIVE_SECKILL_PREHEAT === '1';
const testPassword = process.env.ZMALL_MERCHANT_LIVE_PASSWORD_WRITE === '1';
const testModelPool = process.env.ZMALL_MERCHANT_LIVE_MODEL_POOL_WRITE === '1';
const modelGeneration = process.env.ZMALL_MERCHANT_LIVE_MODEL_GENERATION;
const testCategoryPermissions = process.env.ZMALL_MERCHANT_LIVE_CATEGORY_PERMISSIONS === '1';
const views = [
  ['dashboard', '运营概览', '/merchant/dashboard/today'],
  ['goods-edit', '商品列表', '/items/admin/page'],
  ['goods-stock', '库存管理', '/items/admin/stock/skus'],
  ['goods-replenishment', '补货与采购', '/items/admin/replenishment/overview'],
  ['goods-category', '商品分类', '/categories'],
  ['coupon-list', '优惠券列表', '/coupons/admin/page'],
  ['seckill-item', '秒杀商品', '/seckill/admin/item/list'],
  ['seckill-coupon', '秒杀优惠券', '/seckill/admin/coupon/list'],
  ['comment-list', '评价列表', '/comments/admin/page'],
  ['fans-list', '粉丝列表', '/shop/fans/page'],
  ['shop-profile', '商家信息', '/merchant/profile'],
  ['fans-feed', '推送管理', '/shop/feed/page'],
  ['ai-model-system-images', '模特图池', '/items/admin/ai-model/system-images'],
  ['ai-model-generate', '生成模特图', '/items/admin/ai-model/system-images'],
  ['ai-model-tasks', '任务列表', '/items/admin/ai-model/tasks'],
  ['ai-stats', 'AI 数据看板', '/merchant/dashboard/ai-overview'],
  ['change-password', '修改密码', null],
];

function assertLab() {
  assert.ok(base.protocol === 'http:' && base.hostname === '127.0.0.1' && base.pathname === '/'
    && !base.username && !base.password && !base.search && !base.hash, 'Use the isolated loopback workbench');
  const inspect = execFileSync('docker', ['inspect', 'zmall-test-full-nginx-1', 'zmall-test-full-mysql-1'],
    { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] });
  const [nginx, mysql] = JSON.parse(inspect);
  for (const target of [nginx, mysql]) {
    assert.ok(target.State.Running && target.Config.Labels['com.docker.compose.project'] === 'zmall-test'
      && target.Config.Labels['com.zmall.deploy.role'] === 'full');
  }
  assert.ok(mysql.Mounts.some(mount => mount.Name === 'zmall-test_full-mysql-data' && mount.Destination === '/var/lib/mysql'));
  assert.ok(nginx.NetworkSettings.Ports['18082/tcp']?.some(port => port.HostIp === '127.0.0.1' && port.HostPort === base.port));
}

async function exerciseAddresses(page) {
  const name = '验收仓库-' + Date.now().toString(36);
  const dialog = page.getByRole('dialog');
  const row = page.locator('.el-table__row').filter({ hasText: name });
  async function submit(method, path, action) {
    const [response] = await Promise.all([
      page.waitForResponse(response => path.test(new URL(response.url()).pathname)
        && response.request().method() === method),
      action(),
    ]);
    assert.ok(response.ok(), `Shipping address ${method} returned HTTP ${response.status()}`);
  }

  await page.getByRole('button', { name: '新增发货地址' }).click();
  await dialog.getByPlaceholder('请输入联系人').fill(name);
  await dialog.getByPlaceholder('请输入联系电话').fill('13800000000');
  await dialog.getByPlaceholder('如 广东省').fill('浙江省');
  await dialog.getByPlaceholder('如 深圳市').fill('杭州市');
  await dialog.getByPlaceholder('如 南山区').fill('西湖区');
  await dialog.getByPlaceholder('街道门牌号').fill('隔离验收街 1 号');
  await submit('POST', /^\/api\/merchant\/addresses$/, () => dialog.getByRole('button', { name: /确\s*定/ }).click());
  await expect(row).toBeVisible();

  await row.getByRole('button', { name: '编辑', exact: true }).click();
  await dialog.getByPlaceholder('街道门牌号').fill('隔离验收街 2 号');
  await submit('PUT', /^\/api\/merchant\/addresses\/\d+$/, () => dialog.getByRole('button', { name: /确\s*定/ }).click());
  await expect(row).toContainText('隔离验收街 2 号');
  await submit('PUT', /^\/api\/merchant\/addresses\/\d+\/default$/, () => row.getByRole('button', { name: '设为当前' }).click());
  await expect(row.getByText('当前', { exact: true })).toBeVisible();
  await row.getByRole('button', { name: '删除', exact: true }).click();
  await submit('DELETE', /^\/api\/merchant\/addresses\/\d+$/, () =>
    page.locator('.el-message-box').getByRole('button', { name: /确\s*定/ }).click());
  await expect(row).toHaveCount(0);
  console.log('shop-address-write PASS (create, edit, set default, delete)');
}

async function exerciseGoodsEdit(page) {
  const original = '演示白色上衣';
  const updated = `${original}-联调-${Date.now().toString(36)}`;
  const dialog = page.getByRole('dialog', { name: '编辑商品' });
  const rows = page.locator('.el-table__fixed-right tr.el-table__row');
  for (const [from, to] of [[original, updated], [updated, original]]) {
    await rows.filter({ hasText: from }).getByRole('button', { name: '编辑', exact: true }).click();
    await dialog.getByPlaceholder('请输入商品名称').fill(to);
    const [response] = await Promise.all([
      page.waitForResponse(response => new URL(response.url()).pathname === '/api/items/admin' && response.request().method() === 'PUT'),
      dialog.getByRole('button', { name: /确\s*定/ }).click(),
    ]);
    assert.ok(response.ok(), `Product edit returned HTTP ${response.status()}`);
    await expect(page.locator('.el-table__body-wrapper .el-table__row').getByText(to, { exact: true })).toBeVisible();
  }
  console.log('goods-edit-write PASS (update and restore through the merchant form)');
}

async function expectWrite(page, method, pathname, action) {
  const [response] = await Promise.all([
    page.waitForResponse(response => {
      const actual = new URL(response.url()).pathname;
      return response.request().method() === method && (pathname instanceof RegExp ? pathname.test(actual) : actual === pathname);
    }),
    action(),
  ]);
  assert.ok(response.ok(), `${method} ${pathname} returned HTTP ${response.status()}`);
  return response;
}

async function exerciseStock(page) {
  const row = page.locator('.el-table__body-wrapper .el-table__row').filter({ hasText: '演示白色上衣' });
  const dialog = page.getByRole('dialog', { name: '调整 SKU 库存' });
  const open = () => row.getByRole('button', { name: '调整库存', exact: true }).click();
  const quantity = dialog.getByRole('spinbutton');
  const path = '/api/items/admin/stock/skus/900000001';
  let previousRevision;
  await open();
  await expect(dialog).toContainText('SKU 900000001');
  const original = Number(await quantity.inputValue());
  assert.ok(Number.isSafeInteger(original) && original > 0);
  for (const target of [original + 1, original]) {
    await quantity.fill(String(target));
    await quantity.press('Tab');
    const response = await expectWrite(page, 'PUT', path,
      () => dialog.getByRole('button', { name: '确认', exact: true }).click());
    const write = response.request();
    const { targetStock, expectedRevision } = write.postDataJSON();
    assert.equal(targetStock, target);
    assert.ok(Number.isSafeInteger(expectedRevision));
    if (previousRevision !== undefined) assert.ok(expectedRevision > previousRevision);
    previousRevision = expectedRevision;
    assert.match(write.headers()['idempotency-key'] || '', /^[A-Za-z0-9:_./-]{1,80}$/);
    await expect(dialog).toBeHidden();
    await open();
    await expect(quantity).toHaveValue(String(target));
  }
  await dialog.getByRole('button', { name: '取消', exact: true }).click();
  console.log(`sku-stock-write PASS (set and restore synthetic stock)`);
}

async function exerciseProcurement(page) {
  const prefix = '/api/items/admin/replenishment';
  if (!testAllocation) {
    await page.getByRole('button', { name: '默认策略', exact: true }).click();
    const policy = page.getByRole('dialog', { name: '补货策略' });
    const safety = policy.getByRole('spinbutton').first();
    const newSafety = String(Number(await safety.inputValue()) + 1);
    await safety.fill(newSafety);
    await safety.press('Tab');
    await expectWrite(page, 'PUT', `${prefix}/policies`, () => policy.getByRole('button', { name: '保存版本' }).click());
    await expect(policy).toBeHidden();
    await page.getByRole('button', { name: '默认策略', exact: true }).click();
    await expect(safety).toHaveValue(newSafety);
    await policy.getByRole('button', { name: '取消', exact: true }).click();
  }

  const product = page.locator('.el-table__fixed-right .el-table__row').filter({ hasText: '900000001' });
  await product.getByRole('button', { name: '登记采购', exact: true }).click();
  const purchase = page.getByRole('dialog', { name: '登记采购' });
  if (testAllocation) {
    const quantity = purchase.getByRole('spinbutton');
    await quantity.fill('2');
    await quantity.press('Tab');
  }
  const date = purchase.locator('.el-date-editor input');
  const eta = new Date(Date.now() + 2 * 86400000).toISOString().slice(0, 10) + ' 12:00:00';
  await date.fill(eta);
  await date.press('Enter');
  const created = await expectWrite(page, 'POST', `${prefix}/purchases`,
    () => purchase.getByRole('button', { name: '登记采购单' }).click());
  const { purchase_id: id } = await created.json();
  assert.match(id, /^[a-f0-9-]{36}$/);
  const row = page.locator('.el-table__fixed-right .el-table__row').filter({ hasText: id });
  if (testAllocation) {
    const skuStock = () => page.evaluate(async () => {
      const overview = await ZM.http.get('/items/admin/replenishment/overview');
      return Number(overview.items.find(item => item.sku_id === '900000001').stock_qty);
    });
    const before = await skuStock();
    await row.getByRole('button', { name: '分配收货' }).click();
    const allocation = page.getByRole('dialog', { name: '分配已入库收货' });
    await allocation.getByPlaceholder('选择同 SKU 的已入库明细').click();
    const receiptKey = process.env.ZMALL_MERCHANT_LIVE_RECEIPT_KEY;
    assert.match(receiptKey || '', /^merchant-live-receipt-[a-f0-9]{32}$/);
    await page.getByText(`${receiptKey} / 剩余 1`, { exact: true }).click();
    await expectWrite(page, 'POST', `${prefix}/receipt-allocations`,
      () => allocation.getByRole('button', { name: '确认分配' }).click());
    const purchases = await page.evaluate(() => ZM.http.get('/items/admin/replenishment/purchases'));
    const allocated = purchases.items.find(purchase => purchase.purchase_id === id);
    assert.equal(Number(allocated.received_qty), 1);
    assert.equal(Number(allocated.remaining_qty), 1);
    assert.equal(await skuStock(), before, 'Allocating an already received line must not increment stock again');
    console.log('receipt-allocation-write PASS (partial allocation without changing inventory)');
  }
  await row.getByRole('button', { name: '取消余量' }).click();
  await expectWrite(page, 'POST', `${prefix}/purchases/${id}/cancel`,
    () => page.locator('.el-message-box').getByRole('button', { name: /确\s*定/ }).click());
  await expect(page.locator('.el-table__body-wrapper .el-table__row').filter({ hasText: id })).toContainText('CANCELLED');
  if (!testAllocation) console.log('procurement-write PASS (save policy, register purchase, cancel remaining quantity)');
}

async function exerciseCommentReply(page) {
  const fixture = 'isolated-merchant-reply-fixture';
  const reply = '隔离验收回复-' + Date.now().toString(36);
  const row = page.locator('.el-table__fixed-right .el-table__row').filter({ hasText: fixture });
  await row.getByRole('button', { name: '回复', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '回复评价' });
  await dialog.getByPlaceholder('请输入回复内容').fill(reply);
  await expectWrite(page, 'PUT', '/api/comments/admin/900000001/reply',
    () => dialog.getByRole('button', { name: '确认回复' }).click());
  await expect(page.locator('.el-table__body-wrapper .el-table__row').filter({ hasText: fixture })).toContainText(reply);
  const publicComments = await page.request.get(new URL('/api/comments/item/900000001', base).href);
  assert.ok(publicComments.ok());
  assert.equal((await publicComments.json()).list.find(comment => String(comment.id) === '900000001')?.reply, reply);
  console.log('comment-reply-write PASS (merchant reply persisted and visible through the storefront API)');
}

async function exerciseFeed(page) {
  const content = '隔离验收推送-' + Date.now().toString(36);
  await page.locator('#zma-main button').filter({ hasText: '发布推送' }).click();
  const dialog = page.getByRole('dialog', { name: '发布推送' });
  await dialog.getByPlaceholder('请输入推送内容，如新品上架、促销活动等').fill(content);
  await expectWrite(page, 'POST', '/api/shop/feed', () => dialog.getByRole('button', { name: /^发\s*布$/ }).click());
  const row = page.locator('.el-table__body-wrapper .el-table__row').filter({ hasText: content });
  await page.locator('.el-table__fixed-right .el-table__row').filter({ hasText: content })
    .getByRole('button', { name: '删除', exact: true }).click();
  await expectWrite(page, 'DELETE', /^\/api\/shop\/feed\/\d+$/,
    () => page.locator('.el-message-box').getByRole('button', { name: /确\s*定/ }).click());
  await expect(row).toHaveCount(0);
  console.log('feed-write PASS (publish and remove a synthetic text feed)');
}

async function exerciseShopProfile(page) {
  const name = '隔离联调商家';
  await page.getByPlaceholder('请输入店铺名称').fill(name);
  await page.getByPlaceholder('请输入店铺简介').fill('此店铺仅用于隔离联调');
  await expectWrite(page, 'PUT', '/api/merchant/profile',
    () => page.getByRole('button', { name: '保存信息', exact: true }).click());
  const saved = await page.evaluate(() => ZM.http.get('/merchant/profile'));
  assert.equal(saved.shopName, name);
  console.log('shop-profile-write PASS (save and read the synthetic shop profile)');
}

async function createCoupon(page) {
  const name = '隔离验收优惠券-' + Date.now().toString(36);
  const dialog = page.getByRole('dialog', { name: '添加优惠券' });
  await page.locator('#zma-main button').filter({ hasText: '添加优惠券' }).click();
  await dialog.getByPlaceholder('请输入优惠券名称').fill(name);
  await dialog.getByText('领后N天', { exact: true }).click();
  await expectWrite(page, 'POST', '/api/coupons/admin', () => dialog.getByRole('button', { name: /确\s*定/ }).click());
  return name;
}

async function exerciseCoupon(page) {
  const name = await createCoupon(page);
  const row = page.locator('.el-table__fixed-right .el-table__row').filter({ hasText: name });
  const confirm = () => page.locator('.el-message-box').getByRole('button', { name: /确\s*定/ }).click();
  for (const [action, target] of [['下架', '0'], ['上架', '1']]) {
    await row.getByRole('button', { name: action, exact: true }).click();
    const response = await expectWrite(page, 'PUT', /^\/api\/coupons\/admin\/\d+\/status\/\d+$/, confirm);
    assert.equal(new URL(response.url()).pathname.split('/').pop(), target, 'Coupon page must use the backend status code');
  }
  await row.getByRole('button', { name: '删除', exact: true }).click();
  await expectWrite(page, 'DELETE', /^\/api\/coupons\/admin\/\d+$/, confirm);
  await expect(row).toHaveCount(0);
  console.log('coupon-write PASS (create, delist, relist, delete via the merchant workbench)');
}

async function fillPromotionTime(dialog) {
  const day = new Date(Date.now() + 86400000).toISOString().slice(0, 10);
  for (const [label, time] of [['开抢时间', '12:00:00'], ['结束时间', '13:00:00']]) {
    const date = dialog.getByPlaceholder(label);
    await date.fill(`${day} ${time}`);
    await date.press('Enter');
  }
}

async function exerciseSeckillPreheat(page, kind, id, row) {
  const title = kind === 'item' ? '商品' : '优惠券';
  const path = `/api/seckill/admin/${kind}/preheat`;
  const status = page.locator('.el-table__body-wrapper .el-table__row')
    .filter({ has: page.getByRole('cell', { name: id, exact: true }) });
  const confirm = () => page.locator('.el-message-box').getByRole('button', { name: /确\s*定/ }).click();
  await expect(status.getByText('未预热', { exact: true })).toBeVisible();
  await row.getByRole('button', { name: '预热', exact: true }).click();
  await expectWrite(page, 'POST', `${path}/${id}`, confirm);
  await expect(status.getByText('已预热', { exact: true })).toBeVisible();
  await row.getByRole('button', { name: '清除预热', exact: true }).click();
  await expectWrite(page, 'DELETE', `${path}/${id}`, confirm);
  await expect(status.getByText('未预热', { exact: true })).toBeVisible();

  await page.locator('#zma-main .page-header button').filter({ hasText: '批量预热' }).click();
  const dialog = page.getByRole('dialog', { name: `批量预热秒杀${title}` });
  await dialog.getByText(`ID:${id}`, { exact: true }).locator('..').locator('.el-checkbox').click();
  const response = await expectWrite(page, 'POST', `${path}/batch`,
    () => dialog.getByRole('button', { name: /批量预热\s*\(1\)/ }).click());
  assert.deepEqual(response.request().postDataJSON().map(String), [id]);
  assert.equal(await response.json(), 1);
  await expect(status.getByText('已预热', { exact: true })).toBeVisible();
  console.log(`seckill-${kind}-preheat PASS (single warm-up, clear and batch warm-up)`);
}

async function exerciseSeckillItem(page) {
  const dialog = page.getByRole('dialog', { name: '批量设置秒杀商品' });
  await page.locator('#zma-main button').filter({ hasText: '批量设置秒杀' }).click();
  await dialog.getByText('ID:900000001', { exact: true }).locator('..').locator('.el-checkbox').click();
  await dialog.getByRole('button', { name: '下一步', exact: true }).click();
  const price = dialog.getByRole('spinbutton').first();
  await price.fill('30');
  await price.press('Tab');
  await fillPromotionTime(dialog);
  await expectWrite(page, 'POST', '/api/seckill/admin/item/batch',
    () => dialog.getByRole('button', { name: '确认设置', exact: true }).click());
  const row = page.locator('.el-table__fixed-right .el-table__row').filter({ hasText: '900000001' });
  if (testSeckillPreheat) await exerciseSeckillPreheat(page, 'item', '900000001', row);
  await row.getByRole('button', { name: '转普通', exact: true }).click();
  await expectWrite(page, 'PUT', '/api/seckill/admin/item/convert/900000001',
    () => page.locator('.el-message-box').getByRole('button', { name: /确\s*定/ }).click());
  await expect(row).toHaveCount(0);
  console.log('seckill-item-write PASS (configure a future promotion and convert back to a normal item)');
}

async function exerciseSeckillCoupon(page) {
  const menu = label => page.locator('#zma-navigation .el-menu-item').filter({ hasText: new RegExp(`^${label}$`) });
  const confirm = () => page.locator('.el-message-box').getByRole('button', { name: /确\s*定/ }).click();
  await menu('优惠券列表').click();
  const name = await createCoupon(page);
  await menu('秒杀优惠券').click();
  await page.locator('#zma-main button').filter({ hasText: '批量设置秒杀' }).click();
  const dialog = page.getByRole('dialog', { name: '批量设置秒杀优惠券' });
  const option = dialog.getByText(name, { exact: true }).locator('..');
  const id = (await option.getByText(/^ID:\d+$/).textContent()).trim().slice(3);
  await option.locator('.el-checkbox').click();
  await dialog.getByRole('button', { name: '下一步', exact: true }).click();
  await fillPromotionTime(dialog);
  const config = await expectWrite(page, 'POST', '/api/seckill/admin/coupon/batch',
    () => dialog.getByRole('button', { name: '确认设置', exact: true }).click());
  assert.deepEqual(config.request().postDataJSON().couponIds.map(String), [id]);
  const row = page.locator('.el-table__fixed-right .el-table__row').filter({ hasText: name });
  if (testSeckillPreheat) await exerciseSeckillPreheat(page, 'coupon', id, row);
  await row.getByRole('button', { name: '转普通', exact: true }).click();
  await expectWrite(page, 'PUT', `/api/seckill/admin/coupon/convert/${id}`, confirm);
  await expect(row).toHaveCount(0);
  await menu('优惠券列表').click();
  await row.getByRole('button', { name: '删除', exact: true }).click();
  await expectWrite(page, 'DELETE', `/api/coupons/admin/${id}`, confirm);
  await expect(row).toHaveCount(0);
  console.log('seckill-coupon-write PASS (configure a future promotion and restore the ordinary coupon)');
}

async function exercisePassword(page, username, previous) {
  const next = randomBytes(8).toString('hex');
  await page.getByPlaceholder('请输入原密码').fill(previous);
  await page.getByPlaceholder('请输入新密码（6-20位）').fill(next);
  await page.getByPlaceholder('请再次输入新密码').fill(next);
  await expectWrite(page, 'PUT', '/api/users/password', () => page.getByRole('button', { name: '确认修改' }).click());
  await page.getByRole('button', { name: '去登录' }).click();
  await expect(page.getByPlaceholder('请输入用户名')).toBeVisible();
  const failed = await page.request.post(new URL('/api/users/login', base).href, { data: { username, password: previous } });
  assert.ok(!failed.ok(), 'The old password must be rejected after changing it');
  await page.getByPlaceholder('请输入用户名').fill(username);
  await page.getByPlaceholder('请输入密码').fill(next);
  await page.getByRole('button', { name: /登\s*录/ }).click();
  await expect(page.locator('#zma-main')).toBeVisible();
  assert.equal(await page.evaluate(() => String(JSON.parse(localStorage.getItem('zm-admin-user')).userId)), '900000003');
  console.log('merchant-password-write PASS (old password rejected and new password accepted)');
}

async function exerciseCategoryPermissions(page) {
  const workbench = page.locator('#zma-main');
  await expect(workbench.getByText('全站商品分类由平台管理员维护，商家可以在此查看。')).toBeVisible();
  await expect(workbench.getByRole('button', { name: /新增|编辑|删除/ })).toHaveCount(0);
  const endpoint = new URL('/api/categories', base);
  const missingCategory = new URL('/api/categories/2147483647', base);
  const token = await page.evaluate(() => localStorage.getItem('zm-admin-token'));
  assert.ok(token);
  const headers = { Authorization: 'Bearer ' + token };
  assert.equal((await page.request.get(endpoint.href, { headers })).status(), 200);
  assert.equal((await page.request.post(endpoint.href, { data: {} })).status(), 401);
  assert.equal((await page.request.post(endpoint.href, { headers, data: {} })).status(), 403);
  assert.equal((await page.request.put(missingCategory.href, { headers, data: {} })).status(), 403);
  assert.equal((await page.request.delete(missingCategory.href, { headers })).status(), 403);
  console.log('category-permissions PASS (merchant reads allowed, merchant and anonymous writes denied)');
}

async function uploadModelFixture(page) {
  const url = '/api/items/admin/ai-model/system-images';
  const note = '隔离验收模特图-' + Date.now().toString(36);
  const noteField = '≤50 字，如：站立全身照、白底、干净背景';
  await page.locator('#zma-main button').filter({ hasText: '上传新模特图' }).click();
  const create = page.getByRole('dialog', { name: '上传新模特图' });
  const png = await page.evaluate(() => {
    const canvas = document.createElement('canvas');
    canvas.width = 750;
    canvas.height = 1000;
    const context = canvas.getContext('2d');
    context.fillStyle = '#d4e4e0';
    context.fillRect(0, 0, canvas.width, canvas.height);
    return canvas.toDataURL('image/png').split(',')[1];
  });
  await create.locator('input[type=file]').setInputFiles({ name: 'isolated-model-fixture.png', mimeType: 'image/png', buffer: Buffer.from(png, 'base64') });
  await create.getByText('男', { exact: true }).click();
  await create.getByText('白皙', { exact: true }).click();
  await create.getByPlaceholder(noteField).fill(note);
  const uploaded = await expectWrite(page, 'POST', url, () => create.getByRole('button', { name: '上传并创建' }).click());
  const model = await uploaded.json();
  assert.match(String(model.id), /^\d+$/);
  const imageUrl = new URL(model.imageUrl, base);
  assert.ok(imageUrl.origin === base.origin && imageUrl.pathname.startsWith('/uploads/'));
  const asset = await page.request.get(imageUrl.href);
  assert.ok(asset.ok());
  assert.match(asset.headers()['content-type'], /^image\/png/);
  return { url, model, note, noteField, imageUrl };
}

async function exerciseModelPool(page) {
  const { url, model, note, noteField, imageUrl } = await uploadModelFixture(page);
  const card = page.locator('.model-card').filter({ hasText: note });
  await card.getByRole('button', { name: '编辑', exact: true }).click();
  const edit = page.getByRole('dialog', { name: '编辑模特图元信息' });
  await edit.getByPlaceholder(noteField).fill(`${note}-已编辑`);
  await expectWrite(page, 'PUT', `${url}/${model.id}`, () => edit.getByRole('button', { name: /保\s*存/ }).click());
  await expect(card).toContainText(`${note}-已编辑`);
  await expectWrite(page, 'PUT', `${url}/${model.id}/visibility`, () => card.getByRole('switch').click());
  await expect(card.getByText('已隐藏', { exact: true })).toBeVisible();
  await card.getByRole('button', { name: '删除', exact: true }).click();
  await expectWrite(page, 'DELETE', `${url}/${model.id}`,
    () => page.locator('.el-message-box').getByRole('button', { name: '删除', exact: true }).click());
  await expect(card).toHaveCount(0);
  const token = await page.evaluate(() => localStorage.getItem('zm-admin-token'));
  assert.ok(token);
  const reactivate = await page.request.put(new URL(`${url}/${model.id}/visibility?isActive=1`, base).href,
    { headers: { Authorization: 'Bearer ' + token } });
  assert.equal(reactivate.status(), 400);
  assert.equal((await page.request.get(imageUrl.href)).status(), 200);
  console.log('model-pool-write PASS (upload, edit, hide, delete, reject reactivation and retain the historical image)');
}

async function exerciseModelGeneration(page) {
  const menu = label => page.locator('#zma-navigation .el-menu-item').filter({ hasText: new RegExp(`^${label}$`) });
  const docker = args => execFileSync('docker', args, { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] }).trim();
  const sql = statement => docker(['exec', 'zmall-test-full-mysql-1', 'sh', '-lc',
    'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --protocol=TCP -uroot -N -B hm-item -e "$1"', 'fixture', statement]);
  await menu('模特图池').click();
  const { url, model, imageUrl } = await uploadModelFixture(page);
  const fixtureImage = imageUrl.pathname;
  assert.match(fixtureImage, /^\/uploads\/[a-zA-Z0-9/_-]+\.png$/);
  const token = await page.evaluate(() => localStorage.getItem('zm-admin-token'));
  assert.ok(token);
  const headers = { Authorization: 'Bearer ' + token };
  const read = async path => {
    const res = await page.request.get(new URL(path, base).href, { headers });
    assert.ok(res.ok(), `GET ${path} returned HTTP ${res.status()}`);
    return res.json();
  };
  const balance = async () => (await read('/api/credits/balance/900000002')).balance;
  const product = "id=900000001 AND creater=900000002 AND brand='ZMall Demo'";
  const oldImage = sql(`SELECT IF(image IS NULL,'NULL',IF(image='','EMPTY','SET')) FROM item WHERE ${product}`);
  const oldDetails = sql(`SELECT IFNULL(HEX(detail_images),'NULL') FROM item WHERE ${product}`);
  assert.match(oldDetails, /^(?:NULL|[A-F0-9]*)$/);
  let publishedImage;
  try {
    assert.ok(['NULL', 'EMPTY'].includes(oldImage), 'Only the blank demo product image may be replaced');
    assert.equal(sql(`UPDATE item SET image='${fixtureImage}' WHERE ${product} AND (image IS NULL OR image=''); SELECT ROW_COUNT()`), '1');
    const before = await balance();
    assert.ok(Number.isInteger(before) && before >= 5);
    await menu('生成模特图').click();
    await page.locator('#zma-main button').filter({ hasText: '添加商品' }).click();
    const items = page.getByRole('dialog', { name: '选择商品' });
    await items.locator('tr.el-table__row').filter({ hasText: '演示白色上衣' }).locator('.el-checkbox').click();
    await items.getByRole('button', { name: /确认.*1\/3/ }).click();
    await page.getByRole('button', { name: `选择模特图 ${model.id}`, exact: true }).click();
    const submit = await expectWrite(page, 'POST', '/api/items/admin/ai-model/generate',
      () => page.locator('#zma-main button').filter({ hasText: '生成 AI 模特图' }).click());
    const { taskId } = await submit.json();
    assert.match(taskId, /^[a-f0-9]{32}$/i);
    const submitted = page.locator('.el-message-box');
    await submitted.getByRole('button', { name: '前往任务列表' }).click();
    const success = modelGeneration === 'fixture-success';
    await expect.poll(async () => (await read(`/api/items/admin/ai-model/task/${taskId}`)).status,
      { timeout: 35000 }).toBe(success ? 'SUCCESS' : 'FAILED');
    await expect.poll(balance, { timeout: 12000 }).toBe(success ? before - 5 : before);
    const details = await read(`/api/items/admin/ai-model/task/${taskId}`);
    const row = page.locator('.el-table__body-wrapper .el-table__row').filter({ hasText: taskId });
    await expect(row.getByText(success ? '成功' : '失败', { exact: true })).toBeVisible({ timeout: 36000 });
    if (success) {
      assert.equal(details.resultUrls.length, 1);
      const image = new URL(details.resultUrls[0], base);
      assert.equal(image.origin, base.origin);
      assert.match(image.pathname, new RegExp(`^/uploads/model/${taskId}_[a-zA-Z0-9_-]+[.]jpg$`));
      await expect(row.locator('img').first()).toBeVisible();
      const result = await page.request.get(image.href);
      assert.ok(result.ok());
      assert.match(result.headers()['content-type'], /^image\/jpeg/);
      assert.equal(sql(`SELECT status FROM ai_task WHERE task_id='${taskId}' AND user_id=900000002`), 'SUCCESS');
      console.log('model-generation-fixture PASS (task completed and persisted, local image served and five credits settled)');
      const actions = page.locator('.el-table__fixed-right .el-table__row').filter({ hasText: taskId });
      await actions.getByRole('button', { name: '发布', exact: true }).click();
      const publish = page.getByRole('dialog', { name: /发布到商品详情图/ });
      await publish.getByPlaceholder('选择一个商品').click();
      await page.locator('.el-select-dropdown:visible').getByText('商品 900000001', { exact: true }).click();
      publishedImage = image.pathname;
      await expectWrite(page, 'POST', '/api/items/admin/ai-model/publish',
        () => publish.getByRole('button', { name: '选择发布' }).click());
      const saved = await read('/api/items/900000001');
      assert.equal(saved.image, fixtureImage);
      assert.equal(JSON.parse(saved.detailImages).at(-1), publishedImage);
      assert.equal(String((await read(`/api/items/admin/ai-model/task/${taskId}`)).publishedItemId), '900000001');
      console.log('model-publication-fixture PASS (added the local result to product details)');
    } else {
      assert.match(details.errorMsg, /链式VTON全部失败/);
      console.log('model-generation-failure PASS (real task submission, worker failure, visible status and restored credits)');
    }
  } finally {
    if (['NULL', 'EMPTY'].includes(oldImage)) {
      sql(`UPDATE item SET image=${oldImage === 'NULL' ? 'NULL' : "''"} WHERE ${product} AND image='${fixtureImage}'`);
    }
    if (publishedImage) {
      const original = oldDetails === 'NULL' ? 'NULL' : `UNHEX('${oldDetails}')`;
      sql(`UPDATE item SET detail_images=${original} WHERE ${product} AND JSON_CONTAINS(detail_images,JSON_QUOTE('${publishedImage}'))`);
    }
    docker(['exec', 'zmall-test-full-redis-1', 'sh', '-lc',
      'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli DEL cache:item:900000001']);
    const removed = await page.request.delete(new URL(`${url}/${model.id}`, base).href, { headers });
    assert.ok(removed.ok(), 'The synthetic model image should be removed from the pool');
  }
}

async function run() {
  assertLab();
  const selected = new Set(process.argv.slice(2));
  assert.ok([...selected].every(key => views.some(([id]) => key === id)), 'Unknown workbench view');
  if (testPassword) assert.ok(selected.size === 1 && selected.has('change-password'), 'Select only change-password when using its dedicated fixture');
  if (testSkuStock) assert.ok(testInventory && selected.size === 1 && selected.has('goods-stock'), 'Select only goods-stock for the SKU fixture');
  if (modelGeneration) {
    assert.ok(['failure', 'fixture-success'].includes(modelGeneration), 'Unknown model generation fixture');
    assert.ok(selected.size === 1 && selected.has('ai-model-generate'), 'Select only ai-model-generate');
    const inspect = args => execFileSync('docker', args, { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] }).trim();
    const [worker] = JSON.parse(inspect(['inspect', 'zmall-test-full-ai-models-1']));
    assert.ok(worker.State.Running && worker.Config.Labels['com.docker.compose.project'] === 'zmall-test');
    assert.deepEqual(Object.keys(worker.NetworkSettings.Networks), ['zmall-test_full-net']);
    assert.equal(worker.Config.Labels['com.zmall.test.model-provider'] === 'fixture', modelGeneration === 'fixture-success');
    assert.equal(inspect(['network', 'inspect', 'zmall-test_full-net', '--format', '{{.Internal}}']), 'true');
    assert.equal(inspect(['exec', 'zmall-test-full-ai-models-1', 'python', '-c',
      'from app.core.config import settings as s; print(not any((s.llm_api_key, s.embed_api_key, s.oss_access_key_id)))']), 'True');
  }
  const password = process.env.ZMALL_TEST_DEMO_MERCHANT_PASSWORD;
  const username = testPassword ? 'demo_merchant_password' : 'demo_merchant';
  assert.ok(password, 'Set the isolated merchant fixture password');
  const executablePath = process.env.PLAYWRIGHT_EXECUTABLE_PATH;
  const browser = await chromium.launch(executablePath ? { executablePath } : {});
  const context = await browser.newContext({ serviceWorkers: 'block' });
  try {
    await context.route('**/*', route => {
      const request = route.request();
      const url = new URL(request.url());
      const login = url.pathname === '/api/users/login' && request.method() === 'POST';
      const addressWrite = testAddresses && /^\/api\/merchant\/addresses(?:\/\d+(?:\/default)?)?$/.test(url.pathname)
        && ['POST', 'PUT', 'DELETE'].includes(request.method());
      const goodsWrite = testGoodsEdit && url.pathname === '/api/items/admin' && request.method() === 'PUT'
        && String(request.postDataJSON()?.id) === '900000001';
      const inventoryWrite = testInventory && ((request.method() === 'PUT'
        && url.pathname === '/api/items/admin/replenishment/policies')
        || (testSkuStock && request.method() === 'PUT' && url.pathname === '/api/items/admin/stock/skus/900000001')
        || (request.method() === 'POST' && (/^\/api\/items\/admin\/replenishment\/purchases(?:\/[a-f0-9-]+\/cancel)?$/.test(url.pathname)
          || (testAllocation && url.pathname === '/api/items/admin/replenishment/receipt-allocations'))));
      const socialWrite = testSocial && ((request.method() === 'PUT'
        && ['/api/comments/admin/900000001/reply', '/api/merchant/profile'].includes(url.pathname))
        || (request.method() === 'POST' && url.pathname === '/api/shop/feed')
        || (request.method() === 'DELETE' && /^\/api\/shop\/feed\/\d+$/.test(url.pathname)));
      const couponWrite = (testCoupons || testSeckill) && ((request.method() === 'POST' && url.pathname === '/api/coupons/admin')
        || (request.method() === 'PUT' && /^\/api\/coupons\/admin\/\d+\/status\/\d+$/.test(url.pathname))
        || (request.method() === 'DELETE' && /^\/api\/coupons\/admin\/\d+$/.test(url.pathname)));
      const seckillWrite = testSeckill && ((request.method() === 'POST' && url.pathname === '/api/seckill/admin/item/batch'
        && request.postDataJSON()?.itemIds?.map(String).join(',') === '900000001')
        || (request.method() === 'PUT' && url.pathname === '/api/seckill/admin/item/convert/900000001')
        || (request.method() === 'POST' && url.pathname === '/api/seckill/admin/coupon/batch')
        || (request.method() === 'PUT' && /^\/api\/seckill\/admin\/coupon\/convert\/\d+$/.test(url.pathname))
        || (testSeckillPreheat && (['POST', 'DELETE'].includes(request.method())
          && /^\/api\/seckill\/admin\/(?:item\/preheat\/(?:900000001|batch)|coupon\/preheat\/(?:\d+|batch))$/.test(url.pathname))));
      const passwordWrite = testPassword && request.method() === 'PUT' && url.pathname === '/api/users/password';
      const modelPoolWrite = (testModelPool || modelGeneration) && ((request.method() === 'POST' && url.pathname === '/api/items/admin/ai-model/system-images')
        || (['PUT', 'DELETE'].includes(request.method()) && /^\/api\/items\/admin\/ai-model\/system-images\/\d+(?:\/visibility)?$/.test(url.pathname)));
      const modelGenerate = modelGeneration && request.method() === 'POST' && url.pathname === '/api/items/admin/ai-model/generate'
        && request.postDataJSON()?.itemIds?.map(String).join(',') === '900000001';
      const modelPublish = modelGeneration === 'fixture-success' && request.method() === 'POST'
        && url.pathname === '/api/items/admin/ai-model/publish' && String(request.postDataJSON()?.itemId) === '900000001';
      return url.origin === base.origin && (request.method() === 'GET' || login || addressWrite || goodsWrite || inventoryWrite || socialWrite || couponWrite || seckillWrite || passwordWrite || modelPoolWrite || modelGenerate || modelPublish)
        ? route.continue() : route.abort();
    });
    const page = await context.newPage();
    page.setDefaultTimeout(12000);
    let view;
    const startView = () => { view = { requests: new Set(), paths: new Set(), failures: [] }; };
    startView();
    const owners = new Map();
    page.on('request', request => {
      const url = new URL(request.url());
      if (url.origin !== base.origin || !url.pathname.startsWith('/api/') || url.pathname === '/api/users/login') return;
      owners.set(request, view);
      view.requests.add(request);
    });
    page.on('response', response => {
      const current = owners.get(response.request());
      if (!current) return;
      const path = new URL(response.url()).pathname.slice(4);
      current.paths.add(path);
      if (!response.ok() && response.status() !== 304) current.failures.push(`${response.status()} ${path}`);
    });
    for (const event of ['requestfinished', 'requestfailed']) page.on(event, request => {
      const current = owners.get(request);
      if (!current) return;
      current.requests.delete(request);
      owners.delete(request);
      if (event === 'requestfailed') current.failures.push(`request failed ${new URL(request.url()).pathname}`);
    });
    page.on('pageerror', error => view.failures.push(error.name));

    await page.goto(new URL('/login.html', base).href);
    await page.getByPlaceholder('请输入用户名').fill(username);
    await page.getByPlaceholder('请输入密码').fill(password);
    await page.getByRole('button', { name: /登\s*录/ }).click();
    await expect(page.locator('#zma-main')).toBeVisible();
    assert.equal(await page.evaluate(() => String(JSON.parse(localStorage.getItem('zm-admin-user')).userId)), testPassword ? '900000003' : '900000002');

    for (const [key, label, primary] of views) {
      if (selected.size && !selected.has(key)) continue;
      if (key === 'goods-edit' && !testGoodsEdit) continue;
      if (key === 'change-password' && !testPassword) continue;
      if (key !== 'dashboard') {
        startView();
        const menuItem = page.locator('#zma-navigation .el-menu-item').filter({ hasText: new RegExp(`^${label}$`) });
        await menuItem.click();
      }
      if (primary) await expect.poll(() => view.paths.has(primary) && view.requests.size === 0,
        { message: `${label} must complete ${primary}` }).toBe(true);
      else await expect(page.getByRole('heading', { name: label, exact: true })).toBeVisible();
      const messages = await page.locator('#zma-main').getByText(/图表依赖不可用|加载失败|没有访问权限/).allTextContents();
      const issues = [...new Set([...view.failures, ...messages.map(message => message.trim())])];
      console.log(`${key} ${issues.length ? 'FAIL ' + issues.join(' | ') : 'PASS'} (${view.paths.size} API endpoints)`);
      if (issues.length) process.exitCode = 1;
      else if (key === 'shop-profile' && testAddresses) await exerciseAddresses(page);
      else if (key === 'goods-edit') await exerciseGoodsEdit(page);
      else if (key === 'goods-stock' && testSkuStock) await exerciseStock(page);
      else if (key === 'goods-replenishment' && testInventory) await exerciseProcurement(page);
      else if (key === 'comment-list' && testSocial) await exerciseCommentReply(page);
      else if (key === 'shop-profile' && testSocial) await exerciseShopProfile(page);
      else if (key === 'fans-feed' && testSocial) await exerciseFeed(page);
      else if (key === 'coupon-list' && testCoupons) await exerciseCoupon(page);
      else if (key === 'seckill-item' && testSeckill) await exerciseSeckillItem(page);
      else if (key === 'seckill-coupon' && testSeckill) await exerciseSeckillCoupon(page);
      else if (key === 'change-password') await exercisePassword(page, username, password);
      else if (key === 'goods-category' && testCategoryPermissions) await exerciseCategoryPermissions(page);
      else if (key === 'ai-model-system-images' && testModelPool) await exerciseModelPool(page);
      else if (key === 'ai-model-generate' && modelGeneration) await exerciseModelGeneration(page);
    }
  } finally {
    await browser.close();
  }
}

run().catch(error => {
  console.error(`merchant-live: ${error.message}`);
  process.exitCode = 1;
});
