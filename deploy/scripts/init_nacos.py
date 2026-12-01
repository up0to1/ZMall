"""Publish and verify the exact generated Nacos configuration; never print credentials."""
import json
import os
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path


def publish(base, password, folder, attempts=30, delay=0.5):
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    def request(path, values, post=True):
        encoded = urllib.parse.urlencode(values).encode()
        req = urllib.request.Request(base + path + ('' if post else '?' + encoded.decode()),
                                     data=encoded if post else None)
        with opener.open(req, timeout=15) as response:
            return response.read().decode()
    token = json.loads(request('/v1/auth/login', {'username': 'nacos', 'password': password}))['accessToken']
    for file in sorted(folder.glob('*.yaml')):
        content = file.read_text(encoding='utf-8')
        args = {'accessToken': token, 'dataId': file.name, 'group': 'DEFAULT_GROUP'}
        if request('/v1/cs/configs', {**args, 'content': content, 'type': 'yaml'}).strip() != 'true':
            raise RuntimeError('Nacos rejected config: ' + file.name)
        # Nacos acknowledges the DB write before its read cache has caught up.
        for attempt in range(attempts):
            try:
                if request('/v1/cs/configs', args, post=False) == content:
                    break
            except urllib.error.HTTPError as exc:
                if exc.code != 404:
                    raise
            if attempt + 1 == attempts:
                raise RuntimeError('Nacos content verification timed out: ' + file.name)
            time.sleep(delay)
        print('Published and verified: ' + file.name)


if __name__ == '__main__':
    publish('http://nacos:8848/nacos', os.environ['NACOS_PASSWORD'], Path('/inputs/nacos'))
