const assert = require('node:assert/strict');
const {chromium} = require('playwright');

async function run() {
  const baseURL = 'http://localhost:18080';
  const browser = await chromium.launch({channel: 'msedge'});
  try {
    for (const remember of [false, true]) {
      const ctx = await browser.newContext({baseURL});
      const page = await ctx.newPage();
      await page.goto('/login.html');
      await page.locator('#login-username').fill(process.env.ZMALL_LOGIN_USER);
      await page.locator('#login-password').fill(process.env.ZMALL_LOGIN_PASSWORD);
      await page.getByLabel(/在此设备记住登录/).setChecked(remember);
      await page.getByRole('button', {name:'登录',exact:true}).click();
      await page.waitForURL(baseURL + '/');
      await page.reload();
      assert(await page.evaluate(() => util.isLogin()));
      const next = await browser.newContext({baseURL, storageState: await ctx.storageState()});
      const reopened = await next.newPage();
      await reopened.goto('/');
      assert.equal(await reopened.evaluate(() => util.isLogin()), remember);
      await next.close();
      console.log('Verified session after refresh and fresh context, remember =', remember);
      if (remember) {
        for (const kind of [2, 3]) await verifyPhoto(page, baseURL, kind);
      }
      await ctx.close();
    }
  } finally { await browser.close(); }
}

async function verifyPhoto(page, baseURL, kind) {
  const products = await page.evaluate(() => axios.get('/search/list',{params:{category:'上衣',pageSize:15}}));
  const product = products.list.find(it => it.stock > 0 && it.image.startsWith('/uploads/'));
  const image = await page.request.get(baseURL + product.image);
  assert(image.ok());
  const mark = 'PW-' + Date.now();
  await page.goto('/wardrobe-upload.html');
  await page.getByRole('button',{name:kind === 2 ? /自己的服饰/ : /全身自拍/}).click();
  await page.locator('input[type=file]').setInputFiles({name:'sample.jpg',mimeType:'image/jpeg',buffer:await image.body()});
  await page.getByText(/补充单品信息/).click();
  await page.locator('select').first().selectOption('上衣');
  await page.getByPlaceholder(/通勤、约会/).fill(mark);
  try {
    const submitted = page.waitForResponse(r => r.url().endsWith('/wardrobe') && r.request().method()==='POST');
    await page.getByRole('button',{name:'加入衣橱',exact:true}).click();
    const response = await submitted; assert(response.ok(), 'wardrobe POST '+response.status()+' '+(await response.text()).slice(0,180)); await page.waitForURL('**/wardrobe.html');
    const row = await page.evaluate(async mark => (await axios.get('/wardrobe')).find(w=>w.sceneDesc===mark), mark);
    assert(row && row.itemType === kind);
    await page.goto('/outfit-agent.html');
    const city = page.getByRole('button', {name:'使用默认城市'});
    if (await city.isVisible()) await city.click();
    await page.locator('button.photo-option').filter({hasText:/挑选|自选|选定|自己选/}).first().click();
    await page.locator('.picker-summary-card').filter({hasText:'我的衣橱'}).click();
    const photo = page.locator('.picker-item').filter({hasText:'按照片找相似商品'}).filter({has:page.locator('img[src="'+row.photoUrl+'"]')}).first();
    await photo.click();
    const best = page.locator('.picker-item').first();
    await best.waitFor({timeout:60000});
    assert((await best.innerText()).includes(product.name));
    await best.click();
    await page.getByRole('button',{name:/确认选择/}).click();
    assert((await page.locator('.picked-item-name').first().innerText()).includes(product.name));
    console.log('Verified uploaded photo -> first catalog match -> selected outfit item:',product.id);
  } finally {
    await page.evaluate(async ({mark,kind})=>{
      const rows=await axios.get('/wardrobe');
      for(const row of rows.filter(r=>r.sceneDesc===mark && r.itemType===kind)) await axios.delete('/wardrobe/'+row.id);
    },{mark,kind});
  }
}

run().catch(error=>{console.error(error.message.slice(0,750));process.exitCode=1;});
