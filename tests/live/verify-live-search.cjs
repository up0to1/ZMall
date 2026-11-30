const assert = require('node:assert/strict');
const { chromium } = require('playwright');

async function verify() {
  const base = process.env.ZMALL_BASE_URL || 'http://127.0.0.1:18080';
  const browser = await chromium.launch({executablePath: process.env.PLAYWRIGHT_EXECUTABLE_PATH});
  try {
    const page = await browser.newPage();
    const categories = await page.request.get(base + '/api/categories');
    assert.equal(categories.status(), 200);
    assert.ok(Array.isArray(await categories.json()));
    const predicate = path => response => new URL(response.url()).pathname === '/api/search/' + path;
    async function interact(action) {
      const [list, filters] = await Promise.all([
        page.waitForResponse(predicate('list')),
        page.waitForResponse(predicate('filters')),
        action()
      ]);
      assert.equal(list.status(), 200);
      assert.equal(filters.status(), 200);
      return {list: await list.json(), filters: await filters.json()};
    }
    const initial = await interact(() => page.goto(base + '/search.html'));
    const sample = initial.list.list.find(item => item.category && item.brand);
    assert.ok(sample, 'Live catalog needs a product with a brand and category');
    assert.ok(initial.filters.category.includes(sample.category));
    const panel = page.locator('.commerce-filters');
    if (!await panel.evaluate(el => el.open)) await panel.locator('summary').click();
    const pick = label => panel.getByRole('button', {name: label, exact: true}).click();
    const category = await interact(() => pick(sample.category));
    assert.ok(category.filters.brand.includes(sample.brand));
    assert.ok(category.list.list.every(item => item.category === sample.category));
    const brand = await interact(() => pick(sample.brand));
    assert.ok(brand.list.list.length > 0);
    assert.ok(brand.list.list.every(item => item.brand === sample.brand && item.category === sample.category));
    const bands = [[10000, '低于100元'], [30000, '100至不足300元'], [60000, '300至不足600元'],
      [90000, '600至不足900元'], [160000, '900至不足1600元'], [Infinity, '1600元及以上']];
    const band = bands.findIndex(([upper]) => sample.price < upper);
    const result = await interact(() => pick(bands[band][1]));
    assert.ok(result.list.list.length > 0);
    assert.ok(result.list.list.every(item => item.price >= (band ? bands[band - 1][0] : 0)
      && item.price < bands[band][0] && item.category === sample.category && item.brand === sample.brand));
    await page.locator('.item-list article').first().waitFor();
    console.log(JSON.stringify({categories: initial.filters.category.length, brands: initial.filters.brand.length,
      category: sample.category, brand: sample.brand, price: bands[band][1], matches: result.list.total}));
  } finally {
    await browser.close();
  }
}

verify().catch(error => { console.error(error); process.exitCode = 1; });
