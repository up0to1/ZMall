const assert = require('node:assert/strict');
const {execFileSync} = require('node:child_process');
const {randomUUID} = require('node:crypto');
const {chromium} = require('playwright');

const base = 'http://127.0.0.1:28080';
const db = 'zmall-test-full-mysql-1';
const docker = args => execFileSync('docker', args, {encoding:'utf8', stdio:['ignore','pipe','pipe']}).trim();
const sql = query => docker(['exec',db,'sh','-c','MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql --default-character-set=utf8mb4 -N -B -uroot -e "$1"','fixture',query]);
const suffix = randomUUID().replaceAll('-','').slice(0,10);
const password = 'Zm-7-'+suffix;
const form = {shopName:'验收店 '+suffix,contact:'测试商家',phone:'13900009900',address:'测试地址',description:'隔离验收'};

async function run() {
  assert.equal(process.env.ZMALL_GOVERNANCE_TEST_WRITE,'1');
  assert.equal(docker(['inspect','--format','{{index .Config.Labels "com.docker.compose.project"}} {{range .Mounts}}{{if eq .Destination "/var/lib/mysql"}}{{.Name}}{{end}}{{end}}',db]),'zmall-test zmall-test_full-mysql-data');
  const ports=JSON.parse(docker(['inspect','--format','{{json .NetworkSettings.Ports}}','zmall-test-full-nginx-1']));
  for(const port of [18080,18082]) assert.ok(ports[port+'/tcp'].some(p=>p.HostIp==='127.0.0.1' && Number(p.HostPort)===port+10000));
  const browser=await chromium.launch({executablePath:process.env.PLAYWRIGHT_EXECUTABLE_PATH});
  let adminId;
  try {
    const context=await browser.newContext();
    async function request(method,path,token,data,status=200) {
      const response=await context.request.fetch(base+'/api'+path,{method,data,headers:token?{authorization:'Bearer '+token}:{}});
      assert.equal(response.status(),status,method+' '+path+' HTTP '+response.status());
      const body=await response.text();
      return body && JSON.parse(body);
    }
    const register=async name=>{
      const account=await request('POST','/users/register',null,{username:name+suffix,password});
      assert.match(String(account.id),/^[1-9]\d{0,14}$/);
      return account.id;
    };
    const login=async name=>(await request('POST','/users/login',null,{username:name+suffix,password})).token;
    adminId=await register('gova');
    const owner=await register('govo');
    sql(`UPDATE \`hm-user\`.user SET role=3 WHERE id=${adminId} AND username='gova${suffix}'`);
    const admin=await login('gova');
    async function onboard() {
      const buyer=await login('govo');
      const [prior]=await request('GET','/shop/onboarding',buyer);
      await request('POST','/shop/onboarding',buyer,{...form,version:prior?.version});
      const [app]=await request('GET','/shop/onboarding',buyer);
      await request('PUT','/shop/admin/applications/'+owner+'/approve',admin,{version:app.version});
      return login('govo');
    }
    await request('POST','/users/admin',admin,{username:'xx'+suffix,password,role:2},403);
    await onboard();
    // Seed a documented personal recharge in the isolated wallet, keeping the balance and ledger in sync.
    sql(`START TRANSACTION;
      UPDATE \`hm-user\`.user SET balance=50 WHERE id=${owner} AND balance=0;
      INSERT INTO \`hm-user\`.user_balance_ledger(user_id,business_key,operation_type,amount,delta,before_balance,after_balance,request_hash)
      VALUES (${owner},'personal-${suffix}','RECHARGE',50,50,0,50,SHA2('personal-${suffix}',256)); COMMIT`);
    await request('DELETE','/shop/admin/shops/'+owner,admin);
    assert.equal(sql(`SELECT role,balance FROM \`hm-user\`.user WHERE id=${owner}`),'1\t50');
    assert.equal(sql(`SELECT COUNT(*) FROM \`hm-user\`.user_balance_ledger WHERE user_id=${owner} AND business_key='personal-${suffix}'`),'1');
    const merchant=await onboard();
    const item=sql(`INSERT INTO \`hm-item\`.item(name,stock,creater,status) VALUES ('test-${suffix}',0,${owner},1); SELECT LAST_INSERT_ID()`);
    const sku=sql(`INSERT INTO \`hm-item\`.sku(spu_id,name,sku_code,is_default) VALUES (${item},'灰色 M','test-${suffix}',1); SELECT LAST_INSERT_ID()`);
    sql(`INSERT INTO \`hm-item\`.item_detail_cache_state VALUES (${item},UUID())`);
    const fixture=String(BigInt(Date.now())*1000n+BigInt(parseInt(suffix.slice(0,4),16)%1000));
    const release=sql(`INSERT INTO \`hm-trade\`.legacy_stock_release(order_id,order_detail_id,item_id,merchant_id,quantity) VALUES (${fixture},${fixture},${item},${owner},5); SELECT LAST_INSERT_ID()`);
    async function state(next) {
      const version=Number(sql(`SELECT version FROM \`hm-social\`.shop_governance WHERE merchant_id=${owner}`));
      await request('PUT','/shop/admin/shops/'+owner+'/state?state='+next,admin,{version});
    }
    await state('FROZEN');
    const page=await context.newPage();
    await context.addCookies([{url:'http://127.0.0.1:28082',name:'zm_admin_token',value:merchant}]);
    await page.addInitScript(({merchant,owner})=>{
      localStorage.setItem('zm-admin-token',merchant);
      localStorage.setItem('zm-admin-user',JSON.stringify({userId:owner,role:2}));
    },{merchant,owner});
    await page.goto('http://127.0.0.1:28082/index.html');
    await page.getByText('店铺经营已冻结。',{exact:false}).waitFor({timeout:15000});
    await page.getByText('库存管理',{exact:true}).first().click();
    await page.getByRole('button',{name:'查看待核对记录'}).click();
    await page.getByRole('button',{name:'核对实物'}).click();
    await page.getByRole('dialog').locator('.el-select').click();
    await page.getByText('灰色 M · '+sku,{exact:true}).click();
    await page.getByRole('dialog').locator('.el-input-number input').fill('3');
    await page.getByRole('dialog').locator('.el-input-number input').press('Tab');
    const receipt='/items/admin/legacy-returns/'+release+'/receipt';
    const posted=page.waitForResponse(r=>new URL(r.url()).pathname==='/api'+receipt && r.request().method()==='POST');
    await page.getByRole('button',{name:'确认实收并入库'}).click();
    assert.equal((await posted).status(),200);
    await request('POST',receipt,merchant,{skuId:Number(sku),quantity:3,previouslyReceived:0});
    await Promise.all([1,2].map(()=>request('POST',receipt,merchant,{skuId:Number(sku),quantity:2,previouslyReceived:3})));
    assert.equal(sql(`SELECT stock FROM \`hm-item\`.sku WHERE id=${sku}`),'5');
    assert.equal(sql(`SELECT COUNT(*) FROM \`hm-social\`.merchant_governance_audit WHERE merchant_id=${owner} AND action='LEGACY_RETURN_RECEIPT'`),'2');
    await state('ACTIVE');
    assert.equal(sql(`SELECT status FROM \`hm-item\`.item WHERE id=${item}`),'2');
    await request('PUT','/items/admin/status/'+item+'/1',merchant);
    assert.equal(sql(`SELECT status FROM \`hm-item\`.item WHERE id=${item}`),'1');
    console.log('PASS onboarding, empty-shop retirement and re-entry, freeze, browser SKU receipt, duplicate/concurrent batches, individual relisting');
  } finally {
    try { if(adminId) sql(`UPDATE \`hm-user\`.user SET role=1,status=0 WHERE id=${adminId} AND username='gova${suffix}' AND role=3`); }
    finally { await browser.close(); }
  }
}
run().catch(error=>{console.error(error.message);process.exitCode=1;});
