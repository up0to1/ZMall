"""Local public demo. Only uses the dedicated zmall-demo Compose project."""
import argparse
import os
import secrets
import shutil
import subprocess
import sys
import time
import urllib.request

import prepare

DEPLOY = prepare.DEPLOY
ENV = DEPLOY / 'env/demo.env'
RUNTIME = DEPLOY / 'runtime/demo'


def bootstrap():
    if not ENV.exists():
        prepare.new_private_env(ENV)
        env = prepare.read_env(ENV)
        env.update(PORTAL_PORT='28080', ADMIN_PORT='28081', REFRESH_ADMIN_PORT='28082',
                   DEMO_ADMIN_PASSWORD=secrets.token_hex(16), APP_TAG='demo-v15')
        prepare.write_env(ENV, env)
    env = prepare.read_env(ENV)
    for role in ('BUYER', 'MERCHANT', 'ADMIN'):
        if not env.get('DEMO_' + role + '_PASSWORD'):
            raise ValueError('Missing demo password in deploy/env/demo.env')
    # keytool is also available in the JDK image used by the Java build.
    keys = RUNTIME / 'secrets'
    if not (keys / 'hmall.jks').exists() and not shutil.which('keytool'):
        keys.mkdir(parents=True, exist_ok=True, mode=0o700)
        password = keys / 'jwt-password.once'
        try:
            password.write_bytes(env['JWT_PASSWORD'].encode())
            subprocess.run(['docker', 'run', '--rm', '--network', 'none',
                            '--user', str(os.getuid()) if hasattr(os, 'getuid') else '0',
                            '--mount', f'type=bind,src={keys},dst=/keys', '--entrypoint', 'keytool',
                            env['MAVEN_IMAGE'], '-genkeypair', '-alias', env.get('JWT_ALIAS', 'hmall'),
                            '-keyalg', 'RSA', '-keysize', '2048', '-validity', '3650', '-storetype', 'JKS',
                            '-keystore', '/keys/hmall.jks', '-storepass:file', '/keys/jwt-password.once',
                            '-keypass:file', '/keys/jwt-password.once', '-dname', 'CN=ZMall Demo', '-noprompt'],
                           check=True)
        finally:
            password.unlink(missing_ok=True)
    prepare.prepare('demo', ENV)


def compose(*args, **kwargs):
    base = ['docker', 'compose', '--parallel', '2', '-p', 'zmall-demo', '--project-directory', str(DEPLOY),
            '--env-file', str(RUNTIME / 'compose.env')]
    for name in ('infra', 'apps', 'container', 'demo'):
        base.extend(['-f', str(DEPLOY / f'compose.{name}.yaml')])
    configured = prepare.read_env(RUNTIME / 'compose.env')
    clean = {k: v for k, v in os.environ.items() if k not in configured}
    return subprocess.run([*base, *args], env=clean, check=True, **kwargs)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', nargs='?', default='up', choices=['up', 'prepare', 'stop', 'status', 'check'])
    args = parser.parse_args()
    if args.action in ('up', 'prepare'):
        bootstrap()
    elif not (RUNTIME / 'compose.env').exists():
        raise ValueError('Run demo.py first.')
    if args.action in ('stop', 'status'):
        compose('stop' if args.action == 'stop' else 'ps')
        return
    compose('config', '--quiet')
    if args.action == 'prepare':
        return
    if args.action == 'up':
        compose('up', '--build', '-d', '--wait', '--wait-timeout', '600')
    env = prepare.read_env(ENV)
    # Wait for registration without replaying login requests.
    if args.action == 'up':
        url = 'http://127.0.0.1:' + env['PORTAL_PORT'] + '/api/search/list?pageNo=1&pageSize=1'
        for _ in range(24):
            try:
                with urllib.request.urlopen(url, timeout=5) as response:
                    if response.status == 200:
                        break
            except OSError:
                pass
            time.sleep(3)
        else:
            raise ValueError('The catalog did not become ready. Check the zmall-demo gateway and item-service logs.')
    subprocess.run([sys.executable, str(DEPLOY / 'scripts/acceptance.py'), '--mode', 'demo'], check=True)
    for key in ('PORTAL_PORT', 'REFRESH_ADMIN_PORT', 'ADMIN_PORT'):
        print(key, 'http://127.0.0.1:' + env[key])
    print('Passwords are local to deploy/env/demo.env')


if __name__ == '__main__':
    try:
        main()
    except (OSError, ValueError, subprocess.CalledProcessError) as exc:
        sys.exit('Demo failed: ' + (str(exc) if isinstance(exc, ValueError) else type(exc).__name__))
