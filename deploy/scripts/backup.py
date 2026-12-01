"""Private backup export and guarded independent-project recovery.

Live exports require an application write pause for cross-system consistency.
Restore defaults to validation; explicit apply imports only into a fresh isolated project.
"""
import base64
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import shutil
import tarfile

DEPLOY = Path(__file__).resolve().parents[1]

MYSQL_DUMP = r'''
import os,pymysql
c=pymysql.connect(host='mysql',user='root',password=os.environ['MYSQL_ROOT_PASSWORD'],charset='utf8mb4',autocommit=False)
cur=c.cursor()
cur.execute('SET SESSION TRANSACTION ISOLATION LEVEL REPEATABLE READ')
cur.execute('START TRANSACTION WITH CONSISTENT SNAPSHOT')
print('SET FOREIGN_KEY_CHECKS=0;')
for db in ('hm-cart','hm-item','hm-pay','hm-social','hm-trade','hm-user','nacos','seata'):
 print('CREATE DATABASE IF NOT EXISTS `'+db+'`; USE `'+db+'`;')
 cur.execute('SHOW FULL TABLES FROM `'+db+'`')
 tables=cur.fetchall()
 for table,kind in tables:
  if kind!='BASE TABLE': raise RuntimeError('Views require manual export')
  escaped=table.replace('`','``')
  cur.execute('SHOW CREATE TABLE `'+db+'`.`'+escaped+'`')
  print(cur.fetchone()[1]+';')
  cur.execute('SELECT * FROM `'+db+'`.`'+escaped+'`')
  for row in cur:
   print('INSERT INTO `'+escaped+'` VALUES ('+','.join(c.escape(v) for v in row)+');')
print('SET FOREIGN_KEY_CHECKS=1;')
c.rollback();c.close()
'''

QDRANT_DUMP = r'''
import os,json,urllib.request,urllib.parse,base64
base='http://qdrant:6333'
def request(path,method='GET'):
 req=urllib.request.Request(base+path,method=method,headers={'api-key':os.environ['QDRANT_API_KEY']})
 return urllib.request.urlopen(req,timeout=120).read()
result=[]
for collection in json.loads(request('/collections'))['result']['collections']:
 name=collection['name'];path='/collections/'+urllib.parse.quote(name,safe='')+'/snapshots'
 snapshot=json.loads(request(path,'POST'))['result']['name']
 result.append({'collection':name,'snapshot':snapshot,'data':base64.b64encode(request(path+'/'+urllib.parse.quote(snapshot,safe=''))).decode()})
print(json.dumps(result))
'''


def create(manager):
    manager.config()
    destination = DEPLOY / 'backups' / (datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ') + '-' + manager.mode)
    destination.mkdir(parents=True, mode=0o700)
    # A failed export remains incomplete and cannot pass validate_restore.
    (destination / 'INCOMPLETE').write_text('Backup did not finish. Do not restore.\n', encoding='utf-8')
    (destination / 'mysql.sql').write_text(manager.helper(MYSQL_DUMP, timeout=1800), encoding='utf-8')
    uploads = manager.run(manager.compose('exec', '-T', 'nginx', 'tar', '-czf', '-', '-C', '/srv/uploads', '.'), timeout=1800, binary=True)
    (destination / 'uploads.tar.gz').write_bytes(uploads)
    manager.run(manager.compose('exec', '-T', 'rabbitmq', 'rabbitmqctl', 'export_definitions', '/tmp/zmall-definitions.json'))
    definitions = manager.run(manager.compose('exec', '-T', 'rabbitmq', 'cat', '/tmp/zmall-definitions.json'))
    json.loads(definitions)
    (destination / 'rabbitmq-definitions.json').write_text(definitions, encoding='utf-8')
    manager.run(manager.compose('exec', '-T', 'rabbitmq', 'rm', '-f', '/tmp/zmall-definitions.json'))
    snapshots = json.loads(manager.helper(QDRANT_DUMP, timeout=1800))
    collection_manifest = []
    for number, snapshot in enumerate(snapshots):
        file = 'qdrant-%04d.snapshot' % number
        (destination / file).write_bytes(base64.b64decode(snapshot['data'], validate=True))
        collection_manifest.append({'collection': snapshot['collection'], 'snapshot': snapshot['snapshot'], 'file': file})
    with tarfile.open(destination / 'runtime-private.tar.gz', 'w:gz') as archive:
        archive.add(manager.runtime, arcname=manager.mode)
    files = {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in destination.iterdir() if p.name != 'INCOMPLETE'}
    manifest = {'format': 1, 'mode': manager.mode, 'project': manager.compose()[manager.compose().index('-p') + 1],
                'created_utc': datetime.now(timezone.utc).isoformat(), 'files': files, 'qdrant': collection_manifest,
                'consistency': 'Independent live exports; pause application writes for coordinated consistency.',
                'excluded': ['Redis cache', 'RabbitMQ messages', 'MySQL routines/events/triggers', 'Qdrant aliases']}
    (destination / 'manifest.json').write_text(json.dumps(manifest, indent=2), encoding='utf-8')
    (destination / 'INCOMPLETE').unlink()
    if os.name != 'nt':
        for file in destination.iterdir(): file.chmod(0o600)
    print('Private backup complete: ' + str(destination))
    print('Contains credentials and user data. RabbitMQ messages and MySQL routines/triggers/events are excluded.')


def validate_restore(backup_dir, target_dir, announce=True):
    from manage import CommandError
    if backup_dir is None or target_dir is None:
        raise CommandError('Restore validation requires --backup-dir and --target-dir pointing to an existing empty isolated directory; no data will be restored.')
    backup_dir, target_dir = Path(backup_dir).resolve(), Path(target_dir).resolve()
    if not target_dir.is_dir() or any(target_dir.iterdir()):
        raise CommandError('Restore target must be an existing empty isolated directory.')
    if backup_dir == target_dir or target_dir in backup_dir.parents or backup_dir in target_dir.parents:
        raise CommandError('Restore target must be separate from the backup.')
    if (backup_dir / 'INCOMPLETE').exists(): raise CommandError('Incomplete backup cannot be restored.')
    manifest = json.loads((backup_dir / 'manifest.json').read_text(encoding='utf-8'))
    if manifest.get('format') != 1: raise CommandError('Unsupported backup manifest format.')
    files = manifest.get('files', {})
    required = {'mysql.sql', 'uploads.tar.gz', 'rabbitmq-definitions.json', 'runtime-private.tar.gz'}
    if not required.issubset(files): raise CommandError('Backup manifest is missing required exports.')
    for name, digest in files.items():
        file = backup_dir / name
        if Path(name).name != name or file.is_symlink() or not file.is_file(): raise CommandError('Unsafe or missing backup file.')
        if hashlib.sha256(file.read_bytes()).hexdigest() != digest: raise CommandError('Backup checksum mismatch.')
    for entry in manifest.get('qdrant', []):
        if not isinstance(entry.get('collection'), str) or not entry['collection'] or entry.get('file') not in files:
            raise CommandError('Invalid Qdrant snapshot manifest.')
    if announce:
        print('Backup checksums valid; dry run only. Target remains empty: ' + str(target_dir))
        print('Use --apply --target-project zmall-restore-<unique suffix> to import into a new isolated project; applications remain stopped.')
    return manifest


def guard_project(manager, project):
    import re
    from manage import CommandError, PROJECTS
    if not project or not re.fullmatch(r'zmall-restore-[a-z0-9][a-z0-9-]{5,40}', project) or project in PROJECTS.values():
        raise CommandError('Apply requires a new unique --target-project zmall-restore-<suffix> (6-41 lowercase letters/digits/hyphens).')
    checks = [
        ['docker', 'ps', '-a', '--filter', 'label=com.docker.compose.project=' + project, '--format', '{{.ID}}'],
        ['docker', 'volume', 'ls', '--filter', 'label=com.docker.compose.project=' + project, '--format', '{{.Name}}'],
        ['docker', 'volume', 'ls', '--filter', 'name=^' + project + '_', '--format', '{{.Name}}'],
        ['docker', 'network', 'ls', '--filter', 'label=com.docker.compose.project=' + project, '--format', '{{.ID}}'],
    ]
    for command in checks:
        if manager.run(command, timeout=15).strip():
            raise CommandError('Restore project already exists; select a new isolated project suffix. Existing resources were not changed.')


RESTORE_DATA = r'''
import os,json,time,urllib.request,urllib.parse,uuid,tarfile
from pathlib import Path
import pymysql
from prepare import statements

def wait_connect():
 for attempt in range(60):
  try:return pymysql.connect(host='mysql',user='root',password=os.environ['MYSQL_ROOT_PASSWORD'],charset='utf8mb4',autocommit=True)
  except pymysql.MySQLError:time.sleep(2)
 raise RuntimeError('MySQL readiness timeout')
c=wait_connect();cur=c.cursor()
cur.execute('SHOW DATABASES')
assert set(r[0] for r in cur.fetchall()) <= {'mysql','sys','performance_schema','information_schema'}, 'Target database is not empty'
for sql in statements(Path('/backup/mysql.sql').read_text(encoding='utf-8')):cur.execute(sql)
# Database dumps exclude server accounts; recreate only deployment accounts.
for user,key,databases in [('zmall','MYSQL_PASSWORD',['hm-cart','hm-item','hm-pay','hm-social','hm-trade','hm-user']),('nacos','NACOS_DB_PASSWORD',['nacos']),('seata','SEATA_DB_PASSWORD',['seata'])]:
 cur.execute("CREATE USER IF NOT EXISTS %s@'%%' IDENTIFIED BY %s",(user,os.environ[key]))
 for db in databases:cur.execute('GRANT ALL PRIVILEGES ON `'+db+"`.* TO %s@'%%'",(user,))
c.close()
base='http://qdrant:6333'
def request(path,data=None,method='GET',content_type=None):
 headers={'api-key':os.environ['QDRANT_API_KEY']}
 if content_type:headers['Content-Type']=content_type
 return urllib.request.urlopen(urllib.request.Request(base+path,data=data,method=method,headers=headers),timeout=180).read()
for attempt in range(60):
 try:
  assert not json.loads(request('/collections'))['result']['collections'], 'Qdrant target is not empty'
  break
 except (OSError,urllib.error.URLError):time.sleep(2)
else:raise RuntimeError('Qdrant readiness timeout')
manifest=json.loads(Path('/backup/manifest.json').read_text())
for entry in manifest['qdrant']:
 boundary='zmall'+uuid.uuid4().hex
 data=Path('/backup',entry['file']).read_bytes()
 payload=('--'+boundary+'\r\nContent-Disposition: form-data; name="snapshot"; filename="restore.snapshot"\r\nContent-Type: application/octet-stream\r\n\r\n').encode()+data+('\r\n--'+boundary+'--\r\n').encode()
 path='/collections/'+urllib.parse.quote(entry['collection'],safe='')+'/snapshots/upload?wait=true'
 response=json.loads(request(path,payload,'POST','multipart/form-data; boundary='+boundary))
 assert response.get('status')=='ok', 'Snapshot recovery failed'
uploads=Path('/uploads')
assert not any(uploads.iterdir()), 'Uploads target is not empty'
with tarfile.open('/backup/uploads.tar.gz','r:gz') as archive:
 for member in archive.getmembers():
  path=Path(member.name)
  assert not path.is_absolute() and '..' not in path.parts and not member.issym() and not member.islnk() and (member.isfile() or member.isdir()), 'Unsafe uploads archive member'
 archive.extractall(uploads,filter='data')
print('Isolated MySQL, Qdrant and uploads import completed.')
'''


def apply_restore(manager, backup_dir, target_dir, project):
    from manage import CommandError
    import prepare
    guard_project(manager, project)
    # Validate again after Engine checks; no source Compose services are started.
    manifest = validate_restore(backup_dir, target_dir, announce=False)
    backup_dir, target_dir = Path(backup_dir).resolve(), Path(target_dir).resolve()
    if manifest.get('project') == project: raise CommandError('Restore project must differ from the backup source project.')
    mode = manifest.get('mode')
    if mode not in ('dev-host', 'container', 'linux-test'): raise CommandError('Backup mode is invalid.')
    with tarfile.open(backup_dir / 'runtime-private.tar.gz', 'r:gz') as archive:
        member = archive.getmember(mode + '/compose.env')
        if not member.isfile(): raise CommandError('Backup private environment is missing.')
        raw = archive.extractfile(member).read()
    # Keep credentials in private files and container environment, never command arguments.
    target_dir.mkdir(exist_ok=True)
    env_file = target_dir / 'compose.env'
    env_file.write_bytes(raw)
    if os.name != 'nt': env_file.chmod(0o600)
    values = prepare.read_env(env_file)
    required = ('MYSQL_ROOT_PASSWORD','MYSQL_PASSWORD','NACOS_DB_PASSWORD','SEATA_DB_PASSWORD','QDRANT_API_KEY','RABBITMQ_PASSWORD','MYSQL_IMAGE','QDRANT_IMAGE','RABBITMQ_BASE_IMAGE','APP_TAG','PYTHON_IMAGE')
    if any(not values.get(k) or values[k] == 'GENERATE' for k in required):
        raise CommandError('Backup lacks required private credentials or image versions; target services were not started.')
    script = target_dir / 'restore_data.py'; script.write_text(RESTORE_DATA, encoding='utf-8')
    if os.name != 'nt': script.chmod(0o600)
    volumes = {name: {} for name in ('mysql-data','qdrant-data','rabbitmq-data','uploads')}
    services = {
        'mysql': {'image': '${MYSQL_IMAGE}', 'environment': {'MYSQL_ROOT_PASSWORD': '${MYSQL_ROOT_PASSWORD}'}, 'volumes':['mysql-data:/var/lib/mysql'], 'healthcheck': {'test':['CMD-SHELL','MYSQL_PWD="$$MYSQL_ROOT_PASSWORD" mysql -uroot -e "SELECT 1" >/dev/null'], 'interval':'5s','timeout':'5s','retries':60}},
        'qdrant': {'image':'${QDRANT_IMAGE}', 'environment':{'QDRANT__SERVICE__API_KEY':'${QDRANT_API_KEY}'}, 'volumes':['qdrant-data:/qdrant/storage']},
        'rabbitmq': {'image':project+':rabbitmq', 'build':{'context':str(DEPLOY),'dockerfile':'docker/rabbitmq.Dockerfile','args':{'RABBITMQ_BASE_IMAGE':'${RABBITMQ_BASE_IMAGE}'}}, 'hostname':'rabbitmq', 'environment':{'RABBITMQ_DEFAULT_USER':'zmall','RABBITMQ_DEFAULT_PASS':'${RABBITMQ_PASSWORD}','RABBITMQ_DEFAULT_VHOST':'/hmall'}, 'volumes':['rabbitmq-data:/var/lib/rabbitmq'], 'healthcheck':{'test':['CMD','rabbitmq-diagnostics','-q','ping'],'interval':'5s','timeout':'10s','retries':60}},
        'restore-tools': {'image':project+':tools', 'build':{'context':str(DEPLOY),'dockerfile':'docker/tools.Dockerfile','args':{'PYTHON_IMAGE':'${PYTHON_IMAGE}'}}, 'env_file':[str(env_file)], 'volumes':[str(backup_dir)+':/backup:ro',str(target_dir)+':/restore:ro',str(DEPLOY / 'scripts')+':/tools:ro','uploads:/uploads'], 'environment':{'PYTHONPATH':'/tools'}, 'command':['python','/restore/restore_data.py']}
    }
    compose_file = target_dir / 'compose.restore.json'
    compose_file.write_text(json.dumps({'services':services,'volumes':volumes},indent=2),encoding='utf-8')
    base=['docker','compose','--project-directory',str(target_dir),'-p',project,'--env-file',str(env_file),'-f',str(compose_file)]
    manager.run(base+['config','--quiet'])
    # Sequential image builds and no dependencies: Nacos/db-init/apps cannot start.
    manager.run(base+['build','rabbitmq'],timeout=1800)
    manager.run(base+['build','restore-tools'],timeout=1800)
    guard_project(manager, project)
    manager.run(base+['up','-d','--no-deps','--no-build','--wait','--wait-timeout','360','mysql','qdrant','rabbitmq'],timeout=420)
    manager.run(base+['run','--rm','--no-deps','-T','restore-tools'],timeout=3600)
    manager.run(base+['cp',str(backup_dir / 'rabbitmq-definitions.json'),'rabbitmq:/tmp/restore-definitions.json'])
    manager.run(base+['exec','-T','rabbitmq','rabbitmqctl','import_definitions','/tmp/restore-definitions.json'],timeout=180)
    manager.run(base+['exec','-T','rabbitmq','rm','-f','/tmp/restore-definitions.json'])
    (target_dir / 'RESTORED.json').write_text(json.dumps({'project':project,'source_project':manifest.get('project'),'state':'data imported; applications intentionally not started','excluded':manifest.get('excluded',[])},indent=2),encoding='utf-8')
    print('Data imported into isolated project '+project+'. Applications are stopped; review recovered data and configure services before business acceptance.')
