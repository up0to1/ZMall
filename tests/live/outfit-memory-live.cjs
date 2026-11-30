// Exercise the deployed UI, gateway, retry worker and Qdrant with a disposable failed receipt.
const { chromium } = require('playwright');
const { randomUUID } = require('node:crypto');
const { execFileSync } = require('node:child_process');
const assert = require('node:assert/strict');

const fixture = `
import asyncio, json, sys, uuid
from datetime import datetime
from app.api.deps import get_redis, get_user_episode_store
from app.services.acceptance_outbox import _DUE, _PREFIX
from shared.qdrant_client.user_episode import COLLECTION_USER_EPISODE
async def run():
    action, uid, task = sys.argv[1:]
    uid = int(uid)
    assert str(uuid.UUID(task)) == task
    redis = await get_redis()
    store = await get_user_episode_store()
    key = _PREFIX + str(uid)
    point = str(uuid.uuid5(uuid.NAMESPACE_URL, f'zmall:accepted:{uid}:{task}'))
    result_key = 'ai:task:status:' + task
    get = lambda: store.client.retrieve(COLLECTION_USER_EPISODE, [point], with_vectors=False)
    if action == 'seed':
        assert not get() and not await redis.exists(result_key)
        receipt = dict(taskId=task,userId=uid,accepted=True,finished=True,status='SUCCESS',outfitIndex=0)
        payload = dict(items=[dict(itemId=1,name='本地联调样本')], styles=[], remembered=[],
                       scene='面试验收',season=None,acceptedAt=datetime.now().isoformat())
        job = dict(receipt=receipt,payload=json.dumps(payload),attempts=4,status='failed')
        assert await redis.hsetnx(key,task,json.dumps(job))
        await redis.set(result_key,json.dumps(dict(receipt,outfits=[])),ex=600)
    elif action == 'verify':
        rows = get()
        assert len(rows)==1 and rows[0].payload['scene_desc']=='面试验收'
        assert json.loads(await redis.hget(key,task))['status']=='synced'
    elif action == 'cleanup':
        await redis.zrem(_DUE, f'{uid}:{task}')
        await redis.hdel(key,task)
        await redis.delete(result_key)
        if get():
            store.client.delete(COLLECTION_USER_EPISODE,[point],wait=True)
        assert not get() and not await redis.hexists(key,task)
    await redis.aclose()
asyncio.run(run())
`;
function data(action, user, task) {
  execFileSync('docker', ['exec', '-i', 'zmall-ai-outfit-1', 'python', '-', action, String(user), task],
    {input:fixture, stdio:['pipe','inherit','inherit']});
}
async function run() {
  const browser = await chromium.launch({channel:'msedge'});
  try {
    const page = await browser.newPage({baseURL:'http://localhost:18080'});
    await page.goto('/login.html');
    await page.locator('#login-username').fill(process.env.ZMALL_LOGIN_USER);
    await page.locator('#login-password').fill(process.env.ZMALL_LOGIN_PASSWORD);
    await page.getByRole('button',{name:'登录', exact:true}).click();
    await page.waitForURL('http://localhost:18080/');
    const user = Number(await page.evaluate(() => util.store.get('user-info').userId));
    assert(Number.isSafeInteger(user) && user > 0);
    for (const path of ['/outfit-result.html?', '/outfit-product.html?id=1&']) {
      const task = randomUUID();
      data('seed',user,task);
      try {
        await page.goto(path+'taskId='+task);
        const response = page.waitForResponse(r => r.url().endsWith('/memory/'+task+'/retry'));
        await page.getByRole('button',{name:'重试同步'}).click();
        assert.equal((await response).status(),200);
        await page.getByText('搭配记忆已同步',{exact:true}).waitFor();
        data('verify',user,task);
        console.log(path,'retry, synced UI and stored episode verified');
      } finally { data('cleanup',user,task); }
    }
  } finally { await browser.close(); }
}
run().catch(error => {console.error(error.message);process.exitCode=1;});
