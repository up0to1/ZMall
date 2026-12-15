const { test, expect, noOverflow, item } = require('./fixtures.cjs');

test('platform accepts, decides, closes, then filters the operation audit', async ({app}) => {
  await app.context.addInitScript(() => sessionStorage.setItem('zmall-platform-token','isolated-platform'));
  const base='/orders/admin/complaints';
  const row={id:'91',orderId:'2124423750555217922',packageId:'23',merchantId:'27',kind:'complaint',
    phase:'OPEN',revision:0,steps:[],description:'客服未回复',evidence:'服务单 56',paidAmount:1000,refundedAmount:0};
  app.on('GET',base,({respond}) => respond({rows:[row],hasMore:false}));
  app.on('POST',base+'/91/actions',({call,respond}) => {
    expect(call.body.revision).toBe(row.revision);
    expect(call.body.action).toBe(['ACCEPT','UPHOLD','CLOSE'][row.revision]);
    row.phase=['REVIEW','DECIDED','CLOSED'][row.revision++];
    row.steps.push({...call.body,revision:row.revision});
    return respond(null);
  });
  app.on('GET','/orders/admin/operation-audit',({call,respond}) => respond({
    rows:call.url.searchParams.get('source')==='GOVERNANCE' ?
      [{eventId:'1',source:'GOVERNANCE',actorId:'7',action:'FROZEN',merchantId:'27',targetId:'27'}] : [], hasMore:false
  }));
  const page=app.page;
  await page.goto('/legacy-admin/complaints.html');
  await expect(page.getByText('买家凭证 · 服务单 56')).toBeVisible();
  await noOverflow(page);
  for (const [action,note] of [['受理','受理本案'],['支持买家诉求','已核对服务单'],['结案','商家已回复']]) {
    if (action==='支持买家诉求') await page.getByLabel('处理方式').selectOption('UPHOLD');
    await page.getByLabel('处理说明',{exact:true}).fill(note);
    await page.getByRole('button',{name:'确认'+action}).click();
    await expect(page.getByText(note,{exact:false})).toBeVisible();
  }
  await expect(page.getByRole('heading',{name:/已结案/})).toBeVisible();
  await page.getByRole('button',{name:'经营操作审计'}).click();
  await page.getByLabel('记录来源').selectOption('GOVERNANCE');
  await page.getByRole('button',{name:'查询'}).click();
  await expect(page.getByRole('cell',{name:'冻结经营'})).toBeVisible();
  await noOverflow(page);
});

test('buyer can complain directly and add private evidence', async ({app}) => {
  const parcel={id:'101',status:3,items:[{itemId:'9',name:item.name,num:1}],disputes:[]};
  app.on('GET','/orders/user/page',({respond}) => respond({list:[{id:'9001',status:3,totalFee:15900,
    itemName:item.name,itemCount:1,packageAware:true,packages:[parcel]}],total:1,pages:1}));
  app.on('GET','/orders/9001/review-lines',({respond})=>respond([]));
  app.on('GET','/items',({respond})=>respond([item]));
  app.on('GET','/orders/9001/packages',({respond})=>respond([parcel]));
  const base='/orders/9001/packages/101/disputes';
  app.on('POST',base,({call,respond})=>{
    expect(call.body).toEqual({kind:'complaint',description:'客服未回复',evidence:'服务单 56'});
    parcel.disputes=[{...call.body,id:'19',status:'OPEN',phase:'OPEN',steps:[],revision:0}];
    return respond(null);
  });
  app.on('POST',base+'/19/evidence',({call,respond})=>{
    expect(call.body).toEqual({note:'服务单 57',revision:0});
    parcel.disputes[0].steps.push({action:'EVIDENCE',note:call.body.note,revision:1});
    return respond(null);
  });
  const page=app.page;
  await page.goto('/order.html');
  await page.getByText('投诉商家',{exact:true}).click();
  await page.getByLabel('投诉内容与诉求',{exact:false}).fill('客服未回复');
  await page.getByLabel('投诉凭证',{exact:false}).fill('服务单 56');
  await page.getByRole('button',{name:'提交投诉'}).click();
  await page.getByText('商家投诉：处理中').click();
  await page.getByLabel('补充证据',{exact:false}).fill('服务单 57');
  await page.getByRole('button',{name:'提交证据'}).click();
  await expect(page.getByText(/买家举证.*服务单 57/)).toBeVisible();
});

test('merchant responds to a request on its own package without viewing private buyer notes', async ({app}) => {
  const order={id:'9007199254740993',status:3,orderType:1,packageAware:true,totalFee:15000,itemCount:1};
  const dispute={id:'9007199254740997',kind:'aftersales',status:'OPEN',phase:'WAIT_MERCHANT',revision:2,
    description:'请求核实回寄数量',steps:[{revision:1,action:'EVIDENCE',note:null},{revision:2,action:'ASK_MERCHANT',note:'请提供签收数量'}]};
  const parcel={id:'9007199254740995',status:3,items:[],returnCaseFlow:false,disputes:[dispute]};
  const base='/orders/merchant/'+order.id;
  for (const name of ['sales-trend','top-items']) app.on('GET','/orders/merchant/'+name,({respond})=>respond([]));
  app.on('GET','/orders/merchant/page',({respond})=>respond({list:[order],total:1}));
  app.on('GET',base,({respond})=>respond(order));
  app.on('GET',base+'/packages',({respond})=>respond([parcel]));
  app.on('POST',base+'/packages/'+parcel.id+'/disputes/'+dispute.id+'/reply',({call,respond})=>{
    expect(call.body).toEqual({revision:2,note:'已签收两件'});
    dispute.phase='REVIEW';
    dispute.steps.push({revision:3,action:'REPLY',note:call.body.note});
    return respond(null);
  });
  const page=app.page;
  await page.goto('/admin/index.html');
  const toggle=page.locator('#zma-nav-toggle');
  if (await toggle.isVisible()) await toggle.click();
  await page.locator('#zma-navigation').getByRole('menuitem',{name:'订单列表',exact:true}).click();
  await page.getByRole('button',{name:'详情',exact:true}).click();
  await page.getByText('售后申诉：待商家说明').click();
  await expect(page.getByText(/凭证仅平台可见/)).toBeVisible();
  await page.getByLabel('商家说明',{exact:true}).fill('已签收两件');
  await page.getByRole('button',{name:'提交说明',exact:true}).click();
  await expect(page.getByText(/商家说明.*已签收两件/)).toBeVisible();
});
