"""Read-only checks from the Windows/Linux host for the dev-host middleware."""
import base64
import json
import socket
import urllib.parse
import urllib.request

import pymysql
import prepare


def main():
    runtime = prepare.DEPLOY / 'runtime/dev-host'
    env = prepare.read_env(runtime / 'compose.env')
    ports = prepare.connection_ports('dev-host', env)
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def request(url, data=None, headers=None):
        with opener.open(urllib.request.Request(url, data=data, headers=headers or {}), timeout=15) as response:
            return response.read()

    connection = pymysql.connect(host='127.0.0.1', port=int(ports['MYSQL_PORT']), user='zmall',
                                 password=env['MYSQL_PASSWORD'], database='hm-user', charset='utf8mb4')
    with connection.cursor() as cursor:
        cursor.execute('SELECT COUNT(*) FROM user WHERE id IN (900000001,900000002)')
        assert cursor.fetchone()[0] == 2
    connection.close()
    with socket.create_connection(('127.0.0.1', int(ports['REDIS_PORT'])), timeout=10) as redis:
        password = env['REDIS_PASSWORD'].encode()
        redis.sendall(b'*2\r\n$4\r\nAUTH\r\n$' + str(len(password)).encode() + b'\r\n' + password + b'\r\n')
        assert redis.recv(1024) == b'+OK\r\n'
        redis.sendall(b'*1\r\n$4\r\nPING\r\n')
        assert redis.recv(1024) == b'+PONG\r\n'
    auth = base64.b64encode(('zmall:' + env['RABBITMQ_PASSWORD']).encode()).decode()
    assert json.loads(request('http://127.0.0.1:15672/api/vhosts/%2Fhmall', headers={'Authorization': 'Basic ' + auth}))['name'] == '/hmall'
    assert json.loads(request('http://127.0.0.1:6333/collections', headers={'api-key': env['QDRANT_API_KEY']}))['status'] == 'ok'
    base = 'http://127.0.0.1:8848/nacos/v1'
    login = urllib.parse.urlencode({'username': 'nacos', 'password': env['NACOS_PASSWORD']}).encode()
    token = json.loads(request(base + '/auth/login', data=login))['accessToken']
    query = urllib.parse.urlencode({'dataId': 'shared-redis.yaml', 'group': 'DEFAULT_GROUP', 'accessToken': token})
    config = json.loads(request(base + '/cs/configs?' + query))
    assert config['spring']['redis']['port'] == '${REDIS_PORT:6379}'
    with socket.create_connection((env['DEV_HOST_IP'], 8091), timeout=10):
        pass
    java = prepare.read_env(runtime / 'java.env')
    assert java['REDIS_PORT'] == ports['REDIS_PORT']
    assert json.loads(java['SPRING_APPLICATION_JSON'])['hm.db.port'] == int(ports['MYSQL_PORT'])
    for key in ('PORTAL_PORT', 'ADMIN_PORT', 'REFRESH_ADMIN_PORT'):
        assert request('http://127.0.0.1:' + env[key] + '/')
    print('PASS dev-host authenticated MySQL/Redis/RabbitMQ/Nacos/Qdrant, Seata TCP, IDE port configuration and three sites')


if __name__ == '__main__':
    try:
        main()
    except Exception as error:
        print('FAIL dev-host infrastructure: ' + type(error).__name__)
        raise SystemExit(1)
