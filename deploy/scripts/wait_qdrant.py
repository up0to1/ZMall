import os
import time
import urllib.error
import urllib.request

opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
for attempt in range(60):
    try:
        req = urllib.request.Request('http://qdrant:6333/collections', headers={'api-key': os.environ['QDRANT_API_KEY']})
        with opener.open(req, timeout=3) as response:
            if response.status == 200:
                print('Qdrant API ready')
                break
    except (OSError, urllib.error.URLError):
        if attempt == 59:
            raise SystemExit('Qdrant did not become ready')
        time.sleep(2)
