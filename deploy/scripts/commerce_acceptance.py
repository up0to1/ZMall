"""Opt-in create/cancel/rollback test, restricted to live full-suite synthetic data."""
import json
import sys
import time
import urllib.error

from acceptance import request
from manage import Manager
from prepare import DEPLOY, read_env

QUERY = '''import json,os,pymysql
c=pymysql.connect(host='mysql',user='root',password=os.environ['MYSQL_ROOT_PASSWORD'])
q=c.cursor()
q.execute('SELECT stock FROM `hm-item`.item WHERE id=900000001'); stock=q.fetchone()[0]
q.execute('SELECT COUNT(*) FROM `hm-trade`.`order` WHERE user_id=900000001'); count=q.fetchone()[0]
print(json.dumps({'stock':stock,'orders':count}));c.close()
'''


def validate_target(env, containers):
    if (env.get('PROJECT_NAME'), env.get('DEPLOY_MODE'), env.get('TEST_SUITE')) != ('zmall-test', 'container', 'full'):
        raise ValueError('Commerce writes require the container full suite, never main or inventory.')
    expected = {'nginx', 'mysql'}
    seen = set()
    for container in containers:
        labels = container.get('Config', {}).get('Labels', {})
        service = labels.get('com.docker.compose.service')
        if service not in expected or service in seen:
            raise ValueError('Unexpected acceptance target.')
        if (container.get('Name') != '/zmall-test-full-' + service + '-1'
                or not container.get('State', {}).get('Running')
                or labels.get('com.docker.compose.project') != 'zmall-test'
                or labels.get('com.zmall.deploy.role') != 'full'
                or labels.get('com.zmall.deploy.mode') != 'container'):
            raise ValueError('Acceptance target is not the running full-test suite.')
        if service == 'nginx':
            ports = container.get('HostConfig', {}).get('PortBindings', {}).get('18080/tcp', [])
            if not any(p.get('HostIp') == '127.0.0.1' and p.get('HostPort') == env.get('PORTAL_PORT', '18080') for p in ports):
                raise ValueError('Acceptance HTTP endpoint does not match the full-test container.')
        seen.add(service)
    if seen != expected:
        raise ValueError('Full-test acceptance targets are missing.')


def main():
    env = read_env(DEPLOY / 'runtime/container/compose.env')
    manager = Manager('container')
    targets = json.loads(manager.run(['docker', 'inspect', 'zmall-test-full-nginx-1', 'zmall-test-full-mysql-1']))
    validate_target(env, targets)
    base = 'http://127.0.0.1:' + env.get('PORTAL_PORT', '18080')
    buyer = request(base, '/api/users/login', {'username': 'demo_buyer', 'password': env['DEMO_BUYER_PASSWORD']})
    assert str(buyer['userId']) == '900000001'
    token = buyer['token']
    before = json.loads(manager.helper(QUERY))
    assert before['stock'] >= 2
    body = {'addressId': 900000001, 'paymentType': 5, 'details': [{'itemId': 900000001, 'num': 2}]}
    order_id = request(base, '/api/orders', body, token)
    assert int(order_id) > 0
    after_create = json.loads(manager.helper(QUERY))
    assert after_create == {'stock': before['stock'] - 2, 'orders': before['orders'] + 1}
    request(base, '/api/orders/' + str(order_id) + '/cancel', token=token, method='PUT')
    for attempt in range(20):
        after_cancel = json.loads(manager.helper(QUERY))
        if after_cancel['stock'] == before['stock']:
            break
        time.sleep(0.5)
    assert after_cancel == {'stock': before['stock'], 'orders': before['orders'] + 1}
    body['details'][0]['num'] = before['stock'] + 1
    try:
        request(base, '/api/orders', body, token)
    except urllib.error.HTTPError as error:
        assert error.code in (400, 500), 'Expected business failure, not unavailable routing'
    else:
        raise AssertionError('Oversized order unexpectedly succeeded')
    assert json.loads(manager.helper(QUERY)) == after_cancel
    print('PASS: synthetic order creation deducts stock; cancellation restores stock; failed order leaves no row/stock change')
    print('Only isolated demo data changed. No real payment or model request was made.')


if __name__ == '__main__':
    try:
        main()
    except Exception as error:
        print('Commerce acceptance failed: ' + type(error).__name__, file=sys.stderr)
        sys.exit(1)
