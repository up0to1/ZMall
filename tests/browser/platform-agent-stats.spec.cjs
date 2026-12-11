const { test, expect, noOverflow } = require('./fixtures.cjs');
const path = '/v1/outfit/agent/platform-stats';
const ratio = (n, d) => ({ numerator: n, denominator: d, rate: d ? n/d : null });
const latency = { samples: 0, totalMilliseconds: 0, averageMilliseconds: null };
const trace = { success: 0, failed: 0, task_memory: 0, duplicate: 0 };
const snapshot = (start, end) => ({start,end,terminalDays: [],terminalSummary:{observed:0,success:ratio(0,0),daysWithEvidence:0,requestedDays:7},
  retainedTasks: { observed: 0, traceTasks: 0, undatedExcluded: 0, success: ratio(0,0),
    counts: {SUCCESS:0, FAILED:0, TIMEOUT:0, PROCESSING:0, PENDING:0},
    trace: {model:trace, tool:trace}, modelSuccess:ratio(0,0), toolSuccess:ratio(0,0),
    latency: {generation:latency,model:latency,tool:latency}, failuresByTaskType:{},tokenUsage:null },
  acceptanceReceipts: {observed:0, actions:{cart:0,saved:0,order:0,other:0},cartSynced:ratio(0,0)},
  outfitRecords: {records:0,accepted:0,notAccepted:0,unacted:0,orderLinked:0,distinctLinkedOrders:0,
    acceptance:ratio(0,0),orderLinkage:ratio(0,0)}
});

test('platform statistics display zero denominators as unavailable and run separate fixed evaluation', async ({app}) => {
  await app.context.addInitScript(() => sessionStorage.setItem('zmall-platform-token', 'synthetic-platform-token'));
  app.on('GET', path, ({respond,call}) => respond(snapshot(call.url.searchParams.get('start'), call.url.searchParams.get('end'))));
  app.on('GET', path+'/evaluation', ({respond}) => respond({ dataset:'synthetic-test', modelEvaluated:false,
    metrics:[{name:'场景匹配率',...ratio(5,6)}],passed:0,total:1,cases:[{id:'test',name:'合成规则检查',expected:true,actual:false,passed:false}] }));
  await app.page.goto('/legacy-admin/agent-stats.html');
  await expect(app.page.getByText('暂无保留的终态观测记录。')).toBeVisible();
  await expect(app.page.getByText('暂无（0 样本）').first()).toBeVisible();
  await expect(app.page.getByText('Token 使用量：暂无（未记录）', {exact:false})).toBeVisible();
  await app.page.getByRole('button',{name:'运行固定评测'}).click();
  await expect(app.page.getByText('通过 0 / 1')).toBeVisible();
  await expect(app.page.getByText('合成规则检查')).toBeVisible();
  await expect(app.page.getByText('场景匹配率')).toBeVisible();
  await expect(app.page.getByText('83.3%')).toBeVisible();
  expect(app.requests.find(r=>r.path===path).headers.authorization).toBe('Bearer synthetic-platform-token');
  expect(app.requests.find(r=>r.path===path+'/evaluation').headers.authorization).toBe('Bearer synthetic-platform-token');
  await app.page.setViewportSize({width:375,height:812});
  await noOverflow(app.page);
});

test('platform statistics reject missing authority instead of showing fabricated zeros', async ({app}) => {
  await app.context.addInitScript(() => sessionStorage.setItem('zmall-platform-token','rejected-token'));
  app.on('GET', path, ({respond}) => respond({detail:'forbidden'},403));
  await app.page.goto('/legacy-admin/agent-stats.html');
  await expect(app.page.getByRole('alert')).toContainText('需要有效的平台管理员权限');
  await expect(app.page.getByRole('heading',{name:'当前保留的任务状态'})).toHaveCount(0);
});

test('platform reports token samples, tool outcomes and paid conversions separately', async ({app}) => {
  await app.context.addInitScript(() => sessionStorage.setItem('zmall-platform-token','synthetic-platform-token'));
  app.on('GET', path, ({respond,call}) => {
    const data = snapshot(call.url.searchParams.get('start'), call.url.searchParams.get('end'));
    data.calls = { tokenUsage: 1234, tokenSamples: 2, rows: [
      {phase:'select',action:'re_search',calls:5,success:ratio(3,5),empty:1,failed:1,averageMilliseconds:230}
    ] };
    data.failureReasons = {'库存不足':2};
    data.outfitRecords.paidConversion = ratio(1,4);
    data.outfitRecords.overallPaidConversion = ratio(1,10);
    data.acceptanceReceipts.cartConversion = ratio(3,4);
    respond(data);
  });
  await app.page.goto('/legacy-admin/agent-stats.html');
  await expect(app.page.getByText('Token 使用量：1234')).toBeVisible();
  await expect(app.page.getByRole('row').filter({hasText:'重新检索'})).toContainText('60.0%');
  await expect(app.page.getByText('库存不足')).toBeVisible();
  await expect(app.page.getByText('25.0%', {exact:true})).toBeVisible();
  await expect(app.page.getByText('75.0%', {exact:true})).toBeVisible();
  await noOverflow(app.page);
});
