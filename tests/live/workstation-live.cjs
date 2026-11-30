// Live Docker smoke. Uses the installed Playwright and no fixture server or mock API.
const assert = require('node:assert/strict');
const { mkdir, readFile } = require('node:fs/promises');
const path = require('node:path');
const { chromium } = require('playwright');

const zmall = process.env.ZMALL_LIVE_URL || 'http://127.0.0.1:18080';
const mallwork = process.env.MALLWORK_LIVE_URL || 'http://localhost:5174';
const center = process.env.MALLWORK_CENTER_URL || 'http://127.0.0.1:8010';
const output = path.resolve(__dirname, '../../deploy/backups/workstation-handoff-20261105/browser');
const target = process.argv[2] || 'all';
const inventoryFields = {
  storeId: '#ops-store',
  inventoryConnectionId: '#ops-inventory-connection',
  catalogConnectionId: '#ops-catalog-connection',
  salesConnectionId: '#ops-sales-connection',
  metricVersion: '#ops-metric-version',
};

function liveSkuSpecs(sku) {
  const raw = sku?.specJson ?? sku?.spec_json;
  if (!raw) return {};
  if (typeof raw === 'object' && !Array.isArray(raw)) return raw;
  try {
    const parsed = JSON.parse(raw);
    return parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? parsed : {};
  } catch (_) { return {}; }
}

async function verifyLiveSkuSelection(page, rows) {
  assert.ok(Array.isArray(rows), 'SKU API response must be an array');
  const skus = rows.filter(row => row && row.id != null);
  if (!skus.length) return; // Legacy products without a SKU catalog keep their existing flow.
  const selected = page.locator('.commerce-sku-current');
  const serverDefault = skus.find(row => Number(row.isDefault ?? row.is_default) === 1);
  const initial = serverDefault || (skus.length === 1 ? skus[0] : null);
  if (initial) {
    await selected.waitFor({ state: 'visible' });
    assert.equal(String(await selected.getAttribute('data-sku-id')), String(initial.id),
      'detail page must select the backend default SKU (or sole SKU)');
    const displayedPrice = await page.locator('.detail-price').innerText();
    const expectedPrice = (Number(initial.price) / 100).toFixed(2);
    assert.ok(displayedPrice.includes(expectedPrice), 'displayed price must match selected backend SKU');
  }

  const alternative = skus.find(row => String(row.id) !== String(initial?.id)
    && Number(row.status) === 1 && Number.isSafeInteger(Number(row.price)) && Number(row.price) >= 0
    && Number.isSafeInteger(Number(row.stock)) && Number(row.stock) > 0);
  if (!alternative) return;
  const specs = liveSkuSpecs(alternative);
  if (Object.keys(specs).length) {
    for (const [name, value] of Object.entries(specs)) {
      const option = page.getByRole('group', { name: `选择${name}` })
        .getByRole('button', { name: String(value), exact: true });
      if (await option.isEnabled() && await option.getAttribute('aria-pressed') !== 'true') await option.click();
    }
  } else {
    const label = alternative.name || alternative.skuCode || alternative.sku_code || `规格 ${alternative.id}`;
    const option = page.getByRole('group', { name: '选择规格' })
      .getByRole('button', { name: label, exact: true });
    if (await option.isEnabled()) await option.click();
  }
  await selected.waitFor({ state: 'visible' });
  assert.equal(String(await selected.getAttribute('data-sku-id')), String(alternative.id),
    'selecting backend SKU attributes must change the selected SKU id');
  const displayedPrice = await page.locator('.detail-price').innerText();
  assert.ok(displayedPrice.includes((Number(alternative.price) / 100).toFixed(2)),
    'selected variant price must come from the backend response');
}

async function loadInventoryConfig() {
  const file = process.env.MALLWORK_INVENTORY_TEST_CONFIG;
  assert.ok(file && path.isAbsolute(file), 'Set MALLWORK_INVENTORY_TEST_CONFIG to a private absolute JSON path');
  const endpoint = new URL(mallwork);
  assert.ok(['127.0.0.1', '[::1]', 'localhost'].includes(endpoint.hostname),
    'Use a loopback Mall Work frontend for authenticated testing');
  const config = await readFile(file, 'utf8').then(JSON.parse).catch(() => {
    throw new Error('Cannot read the private inventory test JSON');
  });
  for (const key of [...Object.keys(inventoryFields), 'merchantTokenFile']) {
    assert.ok(typeof config?.[key] === 'string' && config[key].trim(), `Missing inventory test field ${key}`);
  }
  assert.ok(path.isAbsolute(config.merchantTokenFile), 'merchantTokenFile must be an absolute path');
  const token = await readFile(config.merchantTokenFile, 'utf8').catch(() => {
    throw new Error('Cannot read the local short-lived merchant token file');
  });
  assert.ok(token.trim(), 'The merchant token file is empty');
  return { config, token: token.trim() };
}

async function check(browser, name, base, exercise) {
  const context = await browser.newContext({ serviceWorkers: 'block' });
  // Never send requests to outside services during migration acceptance.
  await context.route('**/*', route => {
    const request = route.request();
    return new URL(request.url()).origin === base && request.method() === 'GET'
      ? route.continue() : route.abort();
  });
  const page = await context.newPage();
  page.setDefaultTimeout(15000);
  const errors = [];
  const failed = [];
  page.on('pageerror', error => errors.push(error.name));
  page.on('requestfailed', req => {
    const url = new URL(req.url());
    if (url.origin === base && ['xhr', 'fetch'].includes(req.resourceType())) {
      failed.push(name === 'mallwork-inventory' ? req.method() : `${req.method()} ${url.pathname}`);
    }
  });
  try {
    await exercise(page, context);
    assert.deepEqual(errors, [], `${name} page errors`);
    assert.deepEqual(failed, [], `${name} failed API requests`);
    console.log(`${name}: PASS`);
  } catch (error) {
    await mkdir(output, { recursive: true });
    // Preserve only an anonymized image of the page layout on failure.
    await page.screenshot({ path: path.join(output, `${name}-failure.png`),
      mask: [page.locator('body')], timeout: 5000 }).catch(() => {});
    // Playwright errors may contain typed credentials or store identifiers.
    const message = name === 'mallwork-inventory' && error.name !== 'AssertionError'
      ? 'Browser step failed. See the masked screenshot.' : error.message;
    console.error(`${name}: FAIL: ${message}`);
    process.exitCode = 1;
  } finally {
    await context.close();
  }
}

(async () => {
  assert.ok(['all', 'zmall', 'mallwork', 'mallwork-inventory'].includes(target));
  const inventory = target === 'mallwork-inventory' ? await loadInventoryConfig() : null;
  const browser = await chromium.launch(process.env.PLAYWRIGHT_EXECUTABLE_PATH
    ? { executablePath: process.env.PLAYWRIGHT_EXECUTABLE_PATH }
    : { channel: process.env.PLAYWRIGHT_CHANNEL || (process.platform === 'win32' ? 'msedge' : undefined) });
  try {
    if (inventory) await check(browser, 'mallwork-inventory', mallwork, async page => {
      const { config, token } = inventory;
      const landing = await page.goto(`${mallwork}/ops`).catch(() => null);
      assert.ok(landing?.ok(), 'Operations page did not load');
      for (const [key, selector] of Object.entries(inventoryFields)) {
        await page.locator(selector).fill(config[key]);
      }
      await page.locator('#ops-token').fill(token);
      const inventoryPath = `/ops/v1/stores/${encodeURIComponent(config.storeId.trim())}/inventory`;
      const [response] = await Promise.all([
        page.waitForResponse(r => new URL(r.url()).pathname === inventoryPath && r.request().method() === 'GET'),
        page.getByRole('button', { name: '连接店铺' }).click(),
      ]);
      assert.ok(response.ok(), `Authorized inventory GET returned HTTP ${response.status()}`);
      const payload = await response.json();
      assert.ok(Array.isArray(payload.items), 'Inventory response did not contain an items array');
      const table = page.getByRole('region', { name: 'SKU 库存列表' });
      if (payload.items.length) {
        const sku = payload.items[0]?.external_sku_id;
        assert.ok(typeof sku === 'string' && sku, 'Inventory response did not contain a SKU identifier');
        await table.getByText(`SKU ${sku}`, { exact: false }).first().waitFor({ state: 'visible' });
      } else {
        await table.getByText('还没有商品库存事实。', { exact: false }).waitFor({ state: 'visible' });
      }
      assert.equal(await page.locator('.ops-alert-error').count(), 0, 'Operations page reported a read error');
    });
    if (target === 'all' || target === 'mallwork') await check(browser, 'mallwork', mallwork, async (page, context) => {
      assert.ok((await page.goto(`${mallwork}/`)).ok());
      await page.getByText('先逛逛公开好物', { exact: true }).waitFor({ state: 'visible' });
      await page.getByRole('button', { name: '前台用户登录', exact: true }).click();
      await page.getByRole('heading', { name: '前台用户登录', exact: true }).waitFor();
      await page.getByRole('button', { name: '登录并继续', exact: true }).waitFor();
      const health = await context.request.get(`${mallwork}/health`);
      assert.equal((await health.json()).status, 'ok');
      const ready = await context.request.get(`${center}/health/ready`);
      assert.ok(ready.ok());
      assert.equal((await ready.json()).status, 'ready');
      assert.ok((await page.goto(`${mallwork}/ops`)).ok());
      await page.getByRole('heading', { name: '后台管理登录', exact: true }).waitFor({ state: 'visible' });
    });
    if (target === 'all' || target === 'zmall') await check(browser, 'zmall', zmall, async page => {
      const listing = page.waitForResponse(r => new URL(r.url()).pathname === '/api/search/list');
      assert.ok((await page.goto(`${zmall}/`)).ok());
      const listResponse = await listing;
      assert.ok(listResponse.ok(), `Product list HTTP ${listResponse.status()}`);
      const product = page.locator('.zm-product-info h3 a').first();
      await product.waitFor({ state: 'visible' });
      const skuList = page.waitForResponse(r => /^\/api\/skus\/by-spu\/[^/]+$/.test(new URL(r.url()).pathname)
        && r.request().method() === 'GET');
      const detailPending = page.waitForResponse(r => /^\/api\/items\/[^/]+$/.test(new URL(r.url()).pathname));
      await product.click();
      const [detail, skuResponse] = await Promise.all([detailPending, skuList]);
      assert.ok(detail.ok(), `Product detail HTTP ${detail.status()}`);
      const item = await detail.json();
      assert.ok(skuResponse.ok(), `SKU list HTTP ${skuResponse.status()}`);
      assert.equal(new URL(skuResponse.url()).pathname, `/api/skus/by-spu/${item.id}`,
        'SKU list request must match the opened product');
      await verifyLiveSkuSelection(page, await skuResponse.json());
      await page.locator('.commerce-detail').waitFor({ state: 'visible' });
      const img = page.locator('.commerce-detail img[src*="/uploads/"]').first();
      await img.waitFor({ state: 'visible' });
      await img.evaluate(el => el.decode());
      const upload = await page.request.get(await img.evaluate(el => el.currentSrc));
      assert.ok(upload.ok(), `Uploaded image HTTP ${upload.status()}`);
      assert.match(upload.headers()['content-type'] || '', /^image\//);

      await page.locator('summary').filter({ hasText: '个人中心' }).click();
      const [merchantLogin] = await Promise.all([
        page.waitForEvent('popup'),
        page.getByRole('link', { name: '商家入口', exact: true }).click(),
      ]);
      await merchantLogin.waitForURL(`${zmall}/zm-refresh-admin/login.html`);
      await merchantLogin.getByRole('heading', { name: 'ZMall 商家工作台' }).waitFor({ state: 'visible' });
      await merchantLogin.getByRole('button', { name: /登\s*录/ }).waitFor({ state: 'visible' });
      await merchantLogin.close();
    });
  } finally {
    await browser.close();
  }
})().catch(error => { console.error(error.message); process.exitCode = 1; });
