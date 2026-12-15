"""Private deployment CLI. Commands never print generated configuration or credentials."""
import argparse
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import urllib.error
import urllib.request
import prepare
from inventory_cutover_audit import collect_inventory_counts, evaluate_cutover_readiness

DEPLOY = Path(__file__).resolve().parents[1]
ROOT = DEPLOY.parent
PROJECTS = prepare.PROJECTS
ACTIONS = ('init-env', 'prepare', 'config', 'preflight', 'build', 'create', 'up', 'down', 'status', 'smoke', 'index', 'backup', 'restore', 'migrate-db', 'audit-inventory-cutover')

class CommandError(RuntimeError):
    pass

class Manager:
    def __init__(self, mode, env_file=None):
        if mode not in (*PROJECTS, 'inventory'): raise ValueError('Invalid deployment mode')
        self.mode = mode
        self.runtime = DEPLOY / 'runtime' / mode
        self.env_file = Path(env_file or DEPLOY / 'env/local.env')
        if not self.env_file.is_absolute(): self.env_file = DEPLOY / self.env_file

    def compose(self, *args):
        if self.mode == 'inventory':
            files = ['compose.inventory.yaml']
        else:
            files = ['compose.infra.yaml']
            if self.mode != 'dev-host': files.extend(['compose.apps.yaml', 'compose.test.yaml'])
            files.append('compose.' + self.mode + '.yaml')
        project = PROJECTS.get(self.mode, 'zmall-test')
        command = ['docker', 'compose', '--project-directory', str(DEPLOY), '-p', project, '--env-file', str(self.runtime / 'compose.env')]
        if self.mode != 'dev-host': command.extend(['--profile', 'inventory' if self.mode == 'inventory' else 'full'])
        for file in files: command.extend(['-f', str(DEPLOY / file)])
        return command + list(args)

    def run(self, command, timeout=120, input=None, binary=False):
        # Docker diagnostics can contain resolved credentials; never relay stdout/stderr on failure.
        try:
            result = subprocess.run(command, cwd=DEPLOY, input=input, capture_output=True,
                                    text=not binary, encoding=None if binary else "utf-8",
                                    errors=None if binary else "strict", timeout=timeout, check=False)
        except FileNotFoundError:
            raise CommandError('Install Docker CLI and start Docker Engine, then retry.') from None
        except subprocess.TimeoutExpired:
            raise CommandError('Docker command timed out; check Engine connectivity and service health.') from None
        if result.returncode:
            raise CommandError('Docker command failed (exit %s); inspect Docker locally; diagnostics suppressed to protect credentials.' % result.returncode)
        return result.stdout

    def config(self):
        if not (self.runtime / 'compose.env').is_file():
            raise CommandError('Missing prepared compose.env; run prepare first.')
        self.run(self.compose('config', '--quiet'))

    def preflight(self):
        self.config()
        self.run(['docker', 'info', '--format', '{{.ServerVersion}}'], timeout=15)
        if self.mode == 'inventory':
            env = prepare.read_env(self.runtime / 'compose.env')
            if (env.get('PROJECT_NAME'), env.get('DEPLOY_MODE'), env.get('TEST_SUITE')) != ('zmall-test', 'inventory', 'inventory'):
                raise CommandError('Inventory requires its explicit isolated runtime binding.')
            volume = env.get('INVENTORY_MYSQL_VOLUME', '')
            if not volume or volume.startswith(('zmall_', 'mallwork_')):
                raise CommandError('Refusing an absent or main-environment inventory volume binding.')
            self.run(['docker', 'volume', 'inspect', volume], timeout=15)
            return
        self.guard_test_mode()
        env = prepare.read_env(self.runtime / 'compose.env')
        required = [ROOT / 'zmall-ai/shared/model_client', ROOT / 'zmall/trade-service/src/main/resources/seckill.lua']
        for name in ('ai-models', 'ai-outfit'):
            required.extend([ROOT / f'zmall-ai/{name}/app/main.py', ROOT / f'zmall-ai/{name}/app/prompts'])
        for module, _ in prepare.SERVICES.values():
            required.append(DEPLOY / f'build-resources/{module}/src/main/resources/application.yaml')
        key = Path(env['JWT_KEYSTORE_HOST']) if env.get('JWT_KEYSTORE_HOST') else self.runtime / 'secrets/hmall.jks'
        if not key.is_file() or not env.get('JWT_PASSWORD'):
            raise CommandError('Missing private JWT keystore/password; run prepare (requires keytool) or configure JWT_KEYSTORE_HOST and JWT_PASSWORD.')
        missing = [str(p.relative_to(ROOT)) for p in required if not p.exists() or (p.is_dir() and not any(p.iterdir()))]
        if missing: raise CommandError('Missing private/build inputs: ' + ', '.join(missing) + '; restore private resources and run prepare.')
        rows = self.run(['docker', 'ps', '--format', '{{.Label "com.docker.compose.project"}}|{{.Label "com.zmall.deploy.role"}}'], timeout=15).splitlines()
        active = [row.split('|', 1)[0] for row in rows if row.split('|', 1)[-1] != 'inventory']
        conflicts = set(active) & (set(PROJECTS.values()) - {PROJECTS[self.mode]})
        if conflicts: raise CommandError('Stop the other deployment mode first: ' + ', '.join(sorted(conflicts)))
        if self.mode != 'dev-host':
            for port in [8080, 8081, 8082, 8083, 8084, 8085, 8087, 8089, 9000, 9001]:
                with socket.socket() as connection:
                    connection.settimeout(.2)
                    if connection.connect_ex(('127.0.0.1', port)) == 0:
                        raise CommandError('Local application port %s is active; stop IDE/local services to prevent mixed Nacos registrations.' % port)

    def guard_test_mode(self):
        if self.mode not in ('container', 'linux-test'): return
        rows = self.run(['docker', 'ps', '-a', '--filter', 'label=com.docker.compose.project=zmall-test',
                         '--format', '{{.Label "com.zmall.deploy.role"}}|{{.Label "com.zmall.deploy.mode"}}'], timeout=15)
        for row in rows.splitlines():
            role, _, mode = row.partition('|')
            if role == 'full' and mode != self.mode:
                raise CommandError('Another full-test mode owns existing containers. Remove that mode explicitly before switching; inventory is independent.')

    def test_down(self):
        self.guard_test_mode()
        services = self.run(self.compose('config', '--services')).splitlines()
        if not services: raise CommandError('Refusing unscoped test teardown.')
        # Never project-wide down/remove-orphans: another suite shares this project.
        self.run(self.compose('stop', *services), timeout=180)
        self.run(self.compose('rm', '--force', *services), timeout=180)

    def build(self):
        # One service per invocation: Maven/Python builds cannot compete for memory.
        services = self.run(self.compose('config', '--services')).splitlines()
        import yaml
        definitions = {}
        for file in ('compose.infra.yaml', 'compose.apps.yaml' if self.mode != 'dev-host' else 'compose.dev-host.yaml'):
            definitions.update(yaml.safe_load((DEPLOY / file).read_text(encoding='utf-8'))['services'])
        for name in services:
            if 'build' in definitions.get(name, {}): self.run(self.compose('build', name), timeout=3600)

    def helper(self, script, timeout=120):
        return self.run(self.compose('run', '--rm', '--no-deps', '-T', 'db-init', 'python', '-c', script), timeout=timeout)

    def smoke(self):
        env = prepare.read_env(self.runtime / 'compose.env')
        for key, default in [('PORTAL_PORT', '18080'), ('ADMIN_PORT', '18081'), ('REFRESH_ADMIN_PORT', '18082')]:
            try:
                with urllib.request.urlopen('http://127.0.0.1:' + env.get(key, default) + '/', timeout=10) as response:
                    if response.status != 200 or b'<html' not in response.read(1048576).lower(): raise CommandError('Static site response is not HTML: ' + key)
            except (OSError, ValueError): raise CommandError('Static site unreachable: ' + key) from None
        try:
            url = 'http://127.0.0.1:' + env.get('PORTAL_PORT', '18080') + '/api/search/list?pageNo=1&pageSize=1'
            with urllib.request.urlopen(url, timeout=10) as response:
                page = json.load(response)
            if not isinstance(page, dict) or not isinstance(page.get('list'), list) or 'total' not in page:
                raise CommandError('Gateway search did not return a catalog page.')
        except (OSError, ValueError):
            raise CommandError('Public catalog search failed.') from None
        names = list(prepare.SERVICES) + (['ai-models', 'ai-outfit'] if self.mode != 'dev-host' else [])
        script = '''import os,json,urllib.request,urllib.parse
base='http://nacos:8848/nacos/v1'
data=urllib.parse.urlencode({'username':'nacos','password':os.environ['NACOS_PASSWORD']}).encode()
token=json.load(urllib.request.urlopen(base+'/auth/login',data=data,timeout=10))['accessToken']
for name in NAMES:
 q=urllib.parse.urlencode({'serviceName':name,'accessToken':token,'healthyOnly':'true'})
 hosts=json.load(urllib.request.urlopen(base+'/ns/instance/list?'+q,timeout=10))['hosts']
 assert hosts and all(h.get('healthy') for h in hosts), 'registration unavailable'
'''.replace('NAMES', repr(names))
        if self.mode != 'dev-host':
            script += "\nfor host,port in [('ai-models',9000),('ai-outfit',9001)]:\n assert json.load(urllib.request.urlopen('http://%s:%s/ready'%(host,port),timeout=10))['status']=='UP'\n"
        self.helper(script)
        print('Static sites, Nacos registrations and applicable AI readiness passed; no model generation invoked.')

    def verify_devhost_mysql(self):
        if self.mode != 'dev-host':
            raise CommandError('migrate-db is limited to the dev-host MySQL')
        env = prepare.read_env(self.runtime / 'compose.env')
        expected_image = env.get('MYSQL_IMAGE')
        if not expected_image:
            raise CommandError('Prepared dev-host MySQL image is unavailable')
        project = PROJECTS['dev-host']
        rows = self.run(['docker', 'ps', '--filter', f'label=com.docker.compose.project={project}',
                         '--filter', 'label=com.docker.compose.service=mysql',
                         '--format', '{{.Names}}|{{.Image}}|{{.Status}}']).splitlines()
        if len(rows) != 1:
            raise CommandError('Expected exactly one running dev-host MySQL container')
        name, separator, details = rows[0].partition('|')
        image, separator2, status = details.partition('|')
        if not separator or not separator2 or image != expected_image:
            raise CommandError('Running MySQL does not match the prepared dev-host target')
        if not status.startswith('Up ') or '(healthy)' not in status.lower():
            raise CommandError('dev-host MySQL must be healthy before schema migration')
        mounts_text = self.run(['docker', 'inspect', '--format', '{{json .Mounts}}', name])
        try:
            mounts = json.loads(mounts_text)
        except (TypeError, json.JSONDecodeError):
            raise CommandError('Could not verify dev-host MySQL persistence volume') from None
        durable_mounts = [mount for mount in mounts or []
                          if mount.get('Type') == 'volume'
                          and mount.get('Destination') == '/var/lib/mysql'
                          and str(mount.get('Name', '')).startswith(project + '_')]
        if len(durable_mounts) != 1:
            raise CommandError('dev-host MySQL must use its project named MySQL volume')
        return name

    def migrate_devhost_db(self):
        if self.mode != 'dev-host':
            raise CommandError('migrate-db is limited to the dev-host MySQL')
        self.config()
        self.verify_devhost_mysql()
        env = prepare.read_env(self.runtime / 'compose.env')
        try:
            migrations = prepare.stage_approved_migrations(
                ROOT, self.runtime / 'db',
                include_seata_journal=prepare.seata_journal_enabled(env))
        except (OSError, ValueError) as exc:
            raise CommandError('Reviewed database migration inputs are not ready; reconcile them before retrying.') from None
        print(f'Staged {len(migrations)} reviewed database migrations; running db-init without restarting services.')
        tools_image = 'zmall-tools:' + env.get('APP_TAG', 'local')
        try:
            image_id = self.run(['docker', 'image', 'inspect', '--format', '{{.Id}}', tools_image]).strip()
        except CommandError:
            image_id = ''
        if not image_id:
            self.run(self.compose('build', 'db-init'), timeout=3600)
        output = self.run(self.compose('run', '--rm', '--no-deps', '-T', 'db-init'), timeout=3600)
        for line in output.splitlines():
            if line.startswith(('Initialized schema: ', 'Applied additive migration: ', 'Seeded synthetic demo accounts')):
                print(line)
        print('Database migration command completed.')

    def audit_inventory_cutover(self):
        """Read-only report; it never enables the SKU inventory runtime flag."""
        if self.mode != 'dev-host':
            raise CommandError('audit-inventory-cutover is limited to the dev-host MySQL')
        self.config()
        self.verify_devhost_mysql()
        env = prepare.read_env(self.runtime / 'compose.env')
        if not env.get('MYSQL_ROOT_PASSWORD'):
            raise CommandError('Missing private MySQL root credential; run prepare first.')
        try:
            import pymysql
            connection = pymysql.connect(
                host=env.get('MYSQL_HOST', '127.0.0.1'),
                port=int(env.get('MYSQL_PORT', env.get('DEV_MYSQL_PORT', '13306'))),
                user='root',
                password=env['MYSQL_ROOT_PASSWORD'],
                connect_timeout=5,
                read_timeout=15,
                write_timeout=15,
                autocommit=False,
            )
        except Exception:
            raise CommandError('Could not open the verified dev-host MySQL connection; no database changes were made.') from None
        try:
            counts = collect_inventory_counts(connection)
        except Exception:
            raise CommandError('Read-only inventory audit failed; no database changes were made.') from None
        finally:
            connection.close()

        readiness = evaluate_cutover_readiness(counts)
        print('SKU inventory cutover: ' + ('READY' if readiness['ready'] else 'BLOCKED'))
        for name, count in counts.items():
            print(f'{name}={count}')
        if not readiness['ready']:
            print('blocking_findings=' + ','.join(readiness['blockers']))
            raise CommandError('Resolve the listed legacy order/catalog/stock findings before enabling SKU inventory.')
        print('This audit is read-only and does not enable the runtime flag.')

    def execute(self, action, args=None):
        if self.mode != 'inventory' and action in ('prepare', 'migrate-db', 'create', 'up'):
            private = ('init_db.py', 'database_versions.py', 'seed_demo.py')
            if not prepare.APPROVED_MIGRATIONS or not all((DEPLOY / 'scripts' / name).is_file() for name in private):
                raise CommandError('Missing private database bundle. See deploy/DEMO.md.')
        if action == 'migrate-db': return self.migrate_devhost_db()
        if action == 'audit-inventory-cutover': return self.audit_inventory_cutover()
        if self.mode == 'inventory':
            if action in ('config', 'preflight'): return self.preflight()
            if action == 'create':
                self.preflight()
                return self.run(self.compose('create', '--no-build', '--pull', 'never'), timeout=180)
            if action == 'up':
                self.preflight()
                return self.run(self.compose('up', '-d', '--no-build', '--pull', 'never', '--wait', '--wait-timeout', '180'), timeout=240)
            if action == 'down': return self.test_down()
            if action != 'status':
                raise CommandError('Inventory supports config/preflight/create/up/down/status only; preserve its explicit existing-volume runtime binding.')
        if action == 'init-env': prepare.new_private_env(self.env_file)
        elif action == 'prepare': prepare.prepare(self.mode, self.env_file)
        elif action == 'config': self.config()
        elif action == 'preflight': self.preflight()
        elif action == 'build': self.preflight(); self.build()
        elif action == 'create':
            self.config(); self.guard_test_mode()
            self.run(self.compose('create', '--no-build', '--pull', 'never'), timeout=180)
        elif action == 'up':
            self.preflight(); self.build()
            self.run(self.compose('up', '-d', '--no-build', '--wait', '--wait-timeout', '600'), timeout=660)
        elif action == 'down':
            if self.mode == 'dev-host': self.run(self.compose('down'), timeout=180)
            else: self.test_down()
        elif action == 'status':
            output = self.run(self.compose('ps', '--all', '--format', 'json'))
            rows = json.loads(output) if output.strip().startswith('[') else [json.loads(line) for line in output.splitlines() if line]
            for row in rows: print('%s: %s %s' % (row.get('Service', '?'), row.get('State', '?'), row.get('Health', '')))
        elif action == 'smoke': self.config(); self.smoke()
        elif action == 'index':
            if self.mode == 'dev-host': raise CommandError('Run ai-outfit/scripts/index_items.py explicitly in its local venv with private env; this may bill the embedding provider.')
            self.run(self.compose('exec', '-T', 'ai-outfit', 'python', 'scripts/index_items.py'), timeout=3600)
        elif action in ('backup', 'restore'):
            import backup
            if action == 'backup': backup.create(self)
            else:
                if args.apply: backup.apply_restore(self, args.backup_dir, args.target_dir, args.target_project)
                else: backup.validate_restore(args.backup_dir, args.target_dir)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--mode', choices=(*PROJECTS, 'inventory'), default='dev-host')
    parser.add_argument('--env-file', type=Path, default=DEPLOY / 'env/local.env')
    parser.add_argument('action', choices=ACTIONS)
    parser.add_argument('--backup-dir', type=Path)
    parser.add_argument('--target-dir', type=Path)
    parser.add_argument('--apply', action='store_true', help='Explicitly import backup into a fresh isolated restore project')
    parser.add_argument('--target-project')
    args = parser.parse_args(argv)
    try:
        Manager(args.mode, args.env_file).execute(args.action, args)
        return 0
    except (CommandError, ValueError, OSError, ImportError) as exc:
        # Unexpected OS/parse errors may contain private values: only known diagnostics are safe.
        message = str(exc) if isinstance(exc, CommandError) else 'Private input validation failed; check file paths and required fields locally.'
        print('Deployment failed: ' + message, file=sys.stderr)
        return 1

if __name__ == '__main__': sys.exit(main())
