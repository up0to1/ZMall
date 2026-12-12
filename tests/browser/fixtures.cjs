const { test: base, expect } = require('@playwright/test');

const item = { id: 9, name: '测试棉质衬衫', price: 12900, stock: 5, status: 1, category: '上衣', brand: '测试品牌', image: '/fixture-shirt.svg' };
const sku = { id: 109, spuId: 9, price: 15900, stock: 2, status: 1, isDefault: 1 };
const skus = [
  { ...sku, specJson: JSON.stringify({ 颜色: '白色', 尺码: 'M' }) },
  { id: 110, spuId: 9, price: 16900, stock: 0, status: 1, isDefault: 0, specJson: JSON.stringify({ 颜色: '白色', 尺码: 'L' }) },
  { id: 111, spuId: 9, price: 17900, stock: 1, status: 1, isDefault: 0, specJson: JSON.stringify({ 颜色: '蓝色', 尺码: 'M' }) }
];
const address = { id: 8, contact: '测试用户', mobile: '13800138000', province: '浙江省', city: '杭州市', town: '西湖区', street: '测试路1号', isDefault: true };
const test = base.extend({
  app: async ({ context, page }, use) => {
    const requests = [];
    const unexpected = [];
    const errors = [];
    const handlers = new Map();
    const cart = [];
    await context.addInitScript(() => {
      if (location.origin !== 'http://127.0.0.1:18910' || localStorage.getItem('__zmall_browser_seeded')) return;
      localStorage.setItem('__zmall_browser_seeded', 'yes');
      localStorage.setItem('token', 'isolated-browser-fixture');
      localStorage.setItem('user-info', JSON.stringify({ id: 20, userId: 20, username: '测试账户' }));
      localStorage.setItem('zm-admin-token', 'isolated-admin-fixture');
      localStorage.setItem('zm-admin-user', JSON.stringify({ userId: 20, username: '测试商家', role: 2 }));
      localStorage.setItem('user_city_cache', JSON.stringify({ city: '杭州', country: 'CN', ts: Date.now() }));
    });
    context.on('page', p => p.on('pageerror', e => errors.push(e.stack || e.message)));
    page.on('pageerror', e => errors.push(e.stack || e.message));
    await context.route('**/*', async route => {
      const req = route.request();
      const url = new URL(req.url());
      if (url.hostname !== '127.0.0.1' || url.port !== '18910') return route.abort('blockedbyclient');
      if (url.pathname === '/fixture-shirt.svg') return route.fulfill({ contentType: 'image/svg+xml', body: '<svg xmlns="http://www.w3.org/2000/svg" width="300" height="400"><rect width="300" height="400" fill="#eee"/></svg>' });
      if (!url.pathname.startsWith('/api/')) return route.continue();
      const pathname = url.pathname.slice(4);
      let body;
      try { body = req.postDataJSON(); } catch (_) { body = req.postData(); }
      const call = { path: pathname, method: req.method(), body, headers: req.headers(), url };
      requests.push(call);
      const respond = (data, status = 200) => route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(data) });
      const override = handlers.get(req.method() + ' ' + pathname);
      if (override) return override({ route, req, call, respond });
      if (pathname === '/search/list') return respond({ list: [item], total: 1, pages: 1 });
      if (pathname === '/search/filters') return respond({ category: ['上衣', '下装'], brand: ['测试品牌'] });
      if (pathname === '/orders/merchant/insights') return respond({
        paidOrders: 4, refundedOrders: 1, buyers: 3, repeatBuyers: 1,
        activeSkus: 5, sellingSkus: 2, skuSales: [],
      });
      if (pathname.startsWith('/search/suggestion')) return respond([]);
      if (pathname.startsWith('/categories')) return respond([{ id: 1, name: '上衣' }]);
      if (pathname === '/items/admin/stats/category-distribution') return respond([]);
      if (pathname === '/items/9') return respond(item);
      if (pathname === '/skus/default-by-spu/9') return respond(sku);
      if (pathname === '/skus/by-spu/9') return respond(skus);
      if (pathname === '/skus/109') return respond(skus[0]);
      if (pathname === '/skus/110') return respond(skus[1]);
      if (pathname === '/skus/111') return respond(skus[2]);
      if (pathname === '/skus') return respond([sku]);
      if (pathname === '/carts' && req.method() === 'GET') return respond(cart);
      if (pathname === '/carts' && req.method() === 'POST') {
        cart.push({ ...item, ...body, id: 71, itemId: 9, num: body.num || 1 });
        return respond(null);
      }
      if (pathname === '/carts' && req.method() === 'PUT') {
        const row = cart.find(c => c.id === body.id);
        if (row) row.num = body.num;
        return respond(null);
      }
      if (pathname === '/addresses') return respond([address]);
      if (pathname === '/favorites/9/check') return respond({ isFavorite: false });
      if (pathname === '/browse-history' && req.method() === 'POST') return respond(null);
      if (pathname === '/wardrobe/my-item-ids' || pathname === '/wardrobe') return respond([]);
      if (req.method() === 'GET' && ['/coupons/item/9', '/coupons/user/available', '/coupons/user/received-count'].includes(pathname)) return respond(pathname.endsWith('received-count') ? {} : []);
      if (pathname.startsWith('/comments/item/')) return respond({ list: [], total: 0, pages: 0 });
      if (pathname === '/shop/list') return respond([]);
      if (req.method() === 'GET' && pathname === '/shop/onboarding/my-shop-state') return respond({ state: 'ACTIVE' });
      if (pathname.startsWith('/credits/balance/')) return respond({ balance: 20, walletBalance: 10000, expiringSoon: 0, firstGiftReceived: true });
      if (pathname === '/body-profile') return respond([{ id: 1, gender: 'male', height: 175, weight: 65, isDefault: 1 }]);
      if (pathname === '/v1/outfit/agent/profile') return respond({ confidence: 0 });
      if (pathname === '/v1/outfit/agent/preference-memory') return respond({ items: [], nextOffset: null });
      if (pathname === '/v1/outfit/agent/system-models') return respond([]);
      if (pathname === '/orders/9001') return respond({ id: '9001', status: 1, totalFee: 15900, createTime: new Date(Date.now() - 60000).toISOString().slice(0, 19).replace('T', ' ') });
      if (pathname === '/pay-orders' && req.method() === 'POST') return route.fulfill({ body: '9002' });
      if (pathname === '/merchant/dashboard/today') return respond({ todayOrders: 0, todaySales: 0, todayNewFans: 0, totalItems: 0 });
      if (['/merchant/dashboard/sales', '/merchant/dashboard/top-items', '/merchant/dashboard/seckill'].includes(pathname)) return respond([]);
      if (pathname === '/orders/merchant/stats') return respond({ todayNew: 0, pendingShip: 0, shipped: 0, refunding: 0 });
      unexpected.push(req.method() + ' ' + pathname);
      return respond({ msg: 'Unmocked API: ' + pathname }, 501);
    });
    await use({ page, context, requests, errors, cart, on(method, path, handler) { handlers.set(method + ' ' + path, handler); } });
    expect(unexpected, 'every business request must have an explicit fixture').toEqual([]);
    expect(errors, 'the real pages must not throw JavaScript exceptions').toEqual([]);
  }
});

function deferred() {
  let resolve;
  const promise = new Promise(r => { resolve = r; });
  return { promise, resolve };
}

async function noOverflow(page) {
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1)).toBe(true);
}

module.exports = { test, expect, item, sku, skus, address, deferred, noOverflow };
