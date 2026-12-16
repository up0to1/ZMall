"""Read-only demo API and WebSocket acceptance; never submit model generation."""
import argparse
import asyncio
import json
import sys
import urllib.request
from pathlib import Path

from prepare import DEPLOY, read_env


def request(base, path, data=None, token=None, method=None):
    headers = {'Content-Type': 'application/json'}
    if token:
        headers['Authorization'] = 'Bearer ' + token
    req = urllib.request.Request(base + path, data=json.dumps(data).encode() if data is not None else None, headers=headers, method=method)
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    with opener.open(req, timeout=15) as response:
        body = response.read()
        return json.loads(body) if body else None


async def websocket_ping(base, path, token):
    import websockets
    # Gateway validates the JWT before upgrading; Python receives user-info.
    async with websockets.connect(base + path + '?token=' + token, open_timeout=10) as ws:
        await ws.send('ping')
        reply = await asyncio.wait_for(ws.recv(), timeout=5)
        if reply != 'pong':
            raise RuntimeError('WebSocket did not return pong')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--mode', choices=('dev-host', 'container', 'linux-test', 'demo'), default='container')
    parser.add_argument('--ws', action='store_true', help='Also test both WS routes; needs websockets installed')
    args = parser.parse_args()
    env = read_env(DEPLOY / 'runtime' / args.mode / 'compose.env')
    portal = 'http://127.0.0.1:' + env.get('PORTAL_PORT', '18080')
    merchant = 'http://127.0.0.1:' + env.get('REFRESH_ADMIN_PORT', '18082')
    try:
        buyer = request(portal, '/api/users/login', {'username': 'demo_buyer', 'password': env['DEMO_BUYER_PASSWORD']})
        seller = request(merchant, '/api/users/login', {'username': 'demo_merchant', 'password': env['DEMO_MERCHANT_PASSWORD']})
        assert buyer.get('token') and buyer.get('role') == 1
        assert seller.get('token') and seller.get('role') == 2
        page = request(portal, '/api/search/list?pageNo=1&pageSize=10')
        assert int(page.get('total', 0)) >= 3 and isinstance(page.get('list'), list)
        for item_id in (900000001, 900000002, 900000003):
            item = request(portal, f'/api/items/{item_id}')
            assert int(item['id']) == item_id
            assert item['image'] == f'/uploads/demo-catalog/{item_id}.svg'
            with urllib.request.urlopen(portal + item['image'], timeout=10) as response:
                assert response.headers.get_content_type() == 'image/svg+xml'
                assert response.read(128).startswith(b'<svg')
            skus = request(portal, f'/api/skus/by-spu/{item_id}')
            assert any(int(row['spuId']) == item_id and row['isDefault'] == 1
                       and row['status'] == 1 and row['stock'] > 0 and row['price'] == item['price']
                       for row in skus)
        assert isinstance(request(portal, '/api/carts', token=buyer['token']), list)
        assert isinstance(request(portal, '/api/addresses', token=buyer['token']), list)
        print('PASS: buyer/merchant login, catalog search/detail, product images and default SKUs, authenticated cart and address reads')
        if args.mode == 'demo':
            admin_url = 'http://127.0.0.1:' + env['ADMIN_PORT']
            admin = request(admin_url, '/api/users/login', {'username': 'demo_admin', 'password': env['DEMO_ADMIN_PASSWORD']})
            assert admin.get('token') and admin.get('role') == 3
            users = request(admin_url, '/api/users/admin/page?pageNo=1&pageSize=10', token=admin['token'])
            assert int(users['total']) >= 2
            goods = request(merchant, '/api/items/admin/page?page=1&size=10&onlyMine=true', token=seller['token'])
            assert int(goods['total']) >= 3
            orders = request(portal, '/api/orders/user/page?page=1&size=10&orderId=900000101', token=buyer['token'])
            assert any(str(o['id']) == '900000101' and int(o['status']) == 5 for o in orders['list'])
            print('PASS: platform user list, merchant products and buyer sample order')
        if args.ws:
            asyncio.run(websocket_ping(portal.replace('http:', 'ws:'), '/ws/ai/' + str(buyer['userId']), buyer['token']))
            asyncio.run(websocket_ping(merchant.replace('http:', 'ws:'), '/ws/model/' + str(seller['userId']), seller['token']))
            print('PASS: portal AI outfit and merchant AI model WebSocket authentication/heartbeat')
        print('No generation, order creation, payment or embedding request was made.')
        return 0
    except Exception as exc:
        # A websockets exception may include its URI/JWT; never print exception text.
        print('Acceptance failed: ' + type(exc).__name__, file=sys.stderr)
        return 1


if __name__ == '__main__':
    sys.exit(main())
