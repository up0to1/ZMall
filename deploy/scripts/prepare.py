"""Prepare private, mode-specific deployment inputs without touching any database."""
import argparse
import hashlib
import ipaddress
import json
import os
import re
import secrets
import shutil
import subprocess
from pathlib import Path

DEPLOY = Path(__file__).resolve().parents[1]
ROOT = DEPLOY.parent
PROJECTS = {'dev-host': 'zmall', 'container': 'zmall-test', 'linux-test': 'zmall-test'}
DATABASES = ('hm-cart', 'hm-item', 'hm-pay', 'hm-social', 'hm-trade', 'hm-user', 'nacos', 'seata')
APPROVED_MIGRATIONS = (
    ('hm-item', '20261014_01_sku_inventory.sql'),
    ('hm-trade', '20261014_02_trade_inventory_recovery.sql'),
    ('hm-trade', '20261014_02a_return_receipts.sql'),
    ('hm-trade', '20261014_02b_global_decisions.sql'),
    ('hm-trade', '20261014_02d_checkout_requests.sql'),
    ('hm-item', '20261016_01_catalog_revision.sql'),
    ('hm-item', '20261017_01_item_detail_cache.sql'),
    ('hm-item', '20261022_01_connector_nonce.sql'),
    ('hm-trade', '20261022_01_connector_nonce.sql'),
    ('hm-item', '20261022_02_connector_outbox_delivery.sql'),
    ('hm-trade', '20261022_03_sales_facts.sql'),
    ('hm-user', '20261025_02_source_authority_v21.sql'),
    ('hm-item', '20261027_01_v21_inventory_context.sql'),
    ('hm-item', '20261027_02_outbox_delivery_backfill.sql'),
    ('hm-user', '20261027_01_v21_balance_constraints.sql'),
    ('hm-pay', '20261027_01_v21_pay_reconciliation.sql'),
    ('hm-user', '20261027_04_wallet_credit_purchase.sql'),
    ('hm-pay', '20261027_05_pay_confirmed_ledger_check.sql'),
    ('hm-item', '20261108_01_agent_replenishment_management.sql'),
    ('hm-item', '20261108_02_agent_command_ledger.sql'),
    ('hm-user', '20261108_03_anonymous_user_anchor.sql'),
    ('hm-user', '20261110_01_mallwork_delegated_auth.sql'),
    ('hm-social', '20261110_02_shop_feed_publish_requests.sql'),
    ('hm-social', '20261111_01_merchant_governance.sql'),
    ('hm-trade', '20261111_02_store_packages.sql'),
    ('hm-trade', '20261111_03_order_inventory_mode.sql'),
    ('hm-trade', '20261111_04_legacy_stock_release.sql'),
    ('hm-item', '20261111_05_existing_item_cache_versions.sql'),
    ('hm-user', '20261130_01_wardrobe_photo_storage.sql'),
    ('hm-user', '20261130_02_recommendation_events.sql'),
    ('hm-cart', '20261201_01_cart_business_events.sql'),
    ('hm-trade', '20261201_02_trade_business_events.sql'),
    ('hm-cart', '20261207_01_outfit_cart_receipts.sql'),
    ('hm-item', '20261211_01_item_sync_outbox.sql'),
    ('hm-social', '20261211_02_review_lifecycle.sql'),
    ('hm-trade', '20261212_01_order_support.sql'),
    ('hm-trade', '20261212_02_return_payment_basis.sql'),
    ('hm-trade', '20261212_03_order_return_cases.sql'),
    ('hm-trade', '20261212_04_return_case_receipts.sql'),
    ('hm-trade', '20261212_05_return_case_inventory.sql'),
    ('hm-trade', '20261212_06_return_case_inventory_review.sql'),
    ('hm-item', '20261214_01_public_image_catalog_feed.sql'),
    ('hm-social', '20261215_01_comment_followup.sql'),
    ('hm-item', '20261215_02_shop_funnel.sql'),
    ('hm-trade', '20261215_03_complaint_audit.sql'),
    ('hm-trade', '20261215_04_return_resolution.sql'),
    ('hm-trade', '20261215_05_return_freight.sql'),
    ('hm-user', '20261215_06_freight_wallet.sql'),
)
SEATA_DECISION_JOURNAL_MIGRATION = ('seata', '20261014_02c_seata_decision_journal.sql')
# Append a boundary for each reviewed global schema release. Optional migrations
# and data imports retain their own ledger entries and do not change this number.
SCHEMA_RELEASES = ((1, 'hm-item:20261111_05_existing_item_cache_versions'),
                   (2, 'hm-user:20261130_01_wardrobe_photo_storage'),
                   (3, 'hm-user:20261130_02_recommendation_events'),
                   (4, 'hm-trade:20261201_02_trade_business_events'),
                   (5, 'hm-cart:20261207_01_outfit_cart_receipts'),
                   (6, 'hm-social:20261211_02_review_lifecycle'),
                   (7, 'hm-trade:20261212_01_order_support'),
                   (8, 'hm-trade:20261212_02_return_payment_basis'),
                   (9, 'hm-trade:20261212_03_order_return_cases'),
                   (10, 'hm-trade:20261212_04_return_case_receipts'),
                   (11, 'hm-trade:20261212_05_return_case_inventory'),
                   (12, 'hm-trade:20261212_06_return_case_inventory_review'),
                   (13, 'hm-item:20261214_01_public_image_catalog_feed'),
                   (14, 'hm-user:20261215_06_freight_wallet'))


def schema_releases(migration_hashes):
    """Bind an explicit version to the ordered default migration prefix and its checksums."""
    required = []
    boundaries = {boundary: version for version, boundary in SCHEMA_RELEASES}
    releases = []
    for database, filename in APPROVED_MIGRATIONS:
        key = f'{database}:{Path(filename).stem}'
        required.append((key, migration_hashes[key]))
        if key in boundaries:
            version = boundaries[key]
            marker = f'schema-version:v{version}'
            payload = json.dumps([marker, required], separators=(',', ':')).encode()
            releases.append((version, marker, hashlib.sha256(payload).hexdigest(), tuple(required)))
    if [r[0] for r in releases] != list(range(1, len(SCHEMA_RELEASES) + 1)):
        raise ValueError('Invalid global schema release boundaries')
    return releases
SERVICES = {'gateway': ('hm-gateway', 8080), 'item-service': ('item-service', 8081),
            'cart-service': ('cart-service', 8082), 'user-service': ('user-service', 8083),
            'trade-service': ('trade-service', 8084), 'pay-service': ('pay-service', 8085),
            'social-service': ('social-service', 8087), 'dashboard-service': ('dashboard-service', 8089)}


def read_env(path):
    values = {}
    for line in Path(path).read_text(encoding='utf-8-sig').splitlines():
        line = line.strip()
        if not line or line.startswith('#'):
            continue
        key, sep, value = line.partition('=')
        if not sep or not re.fullmatch(r'[A-Z][A-Z0-9_]*', key):
            raise ValueError('Invalid env assignment (expected UPPER_CASE=value)')
        if len(value) >= 2 and value[0] == value[-1] and value[0] in "\"'":
            value = value[1:-1]
        values[key] = value
    return values


def write_env(path, values):
    # Literal single-quoted dotenv values prevent Compose dollar interpolation.
    for value in values.values():
        if any(c in str(value) for c in "'\n\r"):
            raise ValueError('Env values must not contain single quotes or newlines')
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(''.join(f"{k}='{v}'\n" for k, v in values.items()), encoding='utf-8')
    if os.name != 'nt':
        path.chmod(0o600)


def render(text, values):
    def replace(match):
        key = match.group(1)
        if key not in values:
            raise ValueError(f'Missing template value: {key}')
        return str(values[key])
    return re.sub(r'@@([A-Z][A-Z0-9_]*)@@', replace, text)


def statements(sql):
    """Split SQL outside quotes/comments and honor MySQL DELIMITER directives."""
    buf, quote, i = [], None, 0
    delimiter = ';'
    line_start = True
    while i < len(sql):
        if quote is None and line_start:
            directive = re.match(r'[ \t]*DELIMITER[ \t]+(\S+)[ \t]*(?:\r?\n|$)', sql[i:], re.I)
            if directive:
                if ''.join(buf).strip():
                    raise ValueError('DELIMITER directive inside an SQL statement')
                buf = []
                delimiter = directive.group(1)
                i += len(directive.group(0))
                line_start = True
                continue
        c = sql[i]
        if quote:
            buf.append(c)
            if c == '\\' and i + 1 < len(sql):
                i += 1
                buf.append(sql[i])
                line_start = sql[i] == '\n'
            elif c == quote:
                if i + 1 < len(sql) and sql[i + 1] == quote:
                    i += 1
                    buf.append(sql[i])
                else:
                    quote = None
                line_start = c == '\n'
            else:
                line_start = c == '\n'
        elif sql.startswith(delimiter, i):
            if ''.join(buf).strip():
                yield ''.join(buf).strip()
            buf = []
            i += len(delimiter)
            line_start = False
            continue
        elif sql.startswith('/*', i):
            end = sql.find('*/', i + 2)
            if end < 0:
                raise ValueError('Unterminated SQL comment')
            comment = sql[i:end + 2]
            i = end + 1
            buf.append(' ')
            line_start = line_start and comment.strip() == ''
        elif c == '#' or (sql.startswith('--', i) and (i + 2 == len(sql) or sql[i + 2].isspace())):
            end = sql.find('\n', i)
            if end < 0:
                i = len(sql)
                line_start = False
                continue
            i = end
            buf.append('\n')
            line_start = True
        elif c in "'\"`":
            quote = c
            buf.append(c)
            line_start = False
        elif c == ';':
            # The default delimiter is handled above. A custom delimiter may
            # contain a semicolon, so keep it as part of the statement body.
            buf.append(c)
            line_start = False
        else:
            buf.append(c)
            if c == '\n':
                line_start = True
            elif not (line_start and c.isspace()):
                line_start = False
        i += 1
    if quote:
        raise ValueError('Unterminated SQL quote')
    if ''.join(buf).strip():
        yield ''.join(buf).strip()


def seata_journal_enabled(env):
    """Require an explicit opt-in before installing triggers into a Seata TC schema."""
    value = env.get('ZMALL_ENABLE_SEATA_DECISION_JOURNAL', '0')
    if value not in ('0', '1'):
        raise ValueError('ZMALL_ENABLE_SEATA_DECISION_JOURNAL must be 0 or 1')
    return value == '1'


def numbered_migration_name(order, database, filename):
    description = filename.split('_', 2)[2]
    if filename == '20261022_01_connector_nonce.sql':
        description = f'{database.removeprefix("hm-")}_{description}'
    return f'{order:03d}_{description}'


def migration_relative_path(order, database, filename):
    if (database, filename) == SEATA_DECISION_JOURNAL_MIGRATION:
        return Path('optional/001_seata_decision_journal.sql')
    return Path(numbered_migration_name(order, database, filename))


def approved_migration_sources(root, include_seata_journal=False):
    """Resolve numbered SQL sources without changing IDs already installed in MySQL."""
    root = Path(root)
    migrations = APPROVED_MIGRATIONS + ((SEATA_DECISION_JOURNAL_MIGRATION,) if include_seata_journal else ())
    for order, (database, filename) in enumerate(migrations, 1):
        path = root / 'db' / 'migrations' / migration_relative_path(order, database, filename)
        if not path.is_file():
            raise ValueError(f'Missing approved migration: {database}/{filename}')
        yield database, filename, path


def approved_migrations(root, include_seata_journal=False):
    """Return reviewed source files in application order."""
    return tuple((database, path) for database, _, path in approved_migration_sources(root, include_seata_journal))


def stage_approved_migrations(root, database_input_dir, include_seata_journal=False):
    """Refresh only the reviewed migration bundle without rebuilding app runtime inputs."""
    root = Path(root)
    database_input_dir = Path(database_input_dir)
    manifest_path = database_input_dir / 'manifest.json'
    if not manifest_path.is_file():
        raise ValueError('Existing database schema manifest is required')
    try:
        manifest = json.loads(manifest_path.read_text(encoding='utf-8'))
    except (OSError, json.JSONDecodeError):
        raise ValueError('Existing database schema manifest is invalid') from None
    if not isinstance(manifest, dict) or set(manifest) != set(DATABASES):
        raise ValueError('Existing database schema manifest is incomplete')
    if any(not (database_input_dir / f'{database}.sql').is_file() for database in DATABASES):
        raise ValueError('Existing database schema baseline is incomplete')

    sources = tuple(approved_migration_sources(root, include_seata_journal=include_seata_journal))
    expected = {Path(database) / filename for database, filename, _ in sources}
    migration_root = database_input_dir / 'migrations'
    if migration_root.is_symlink():
        raise ValueError('Migration input directory must not be a symbolic link')
    staged = ({path.relative_to(migration_root) for path in migration_root.rglob('*.sql')}
              if migration_root.exists() else set())
    unexpected = staged - expected
    if unexpected:
        raise ValueError('Unapproved runtime migration exists; reconcile it before migration')

    for database, filename, source in sources:
        destination = migration_root / database / filename
        if destination.is_file():
            if destination.read_bytes() != source.read_bytes():
                raise ValueError('Staged migration differs from reviewed source; reconcile it before migration')
            continue
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(source, destination)

    actual = {path.relative_to(migration_root) for path in migration_root.rglob('*.sql')}
    if actual != expected:
        raise ValueError('Reviewed database migration bundle is incomplete')
    files = {}
    for database, filename, source in sources:
        relative = (Path(database) / filename).as_posix()
        files[relative] = hashlib.sha256(source.read_bytes()).hexdigest()
    manifest_tmp = migration_root / 'manifest.json.tmp'
    manifest_tmp.write_text(json.dumps({'format': 1, 'files': files}, indent=2), encoding='utf-8')
    manifest_tmp.replace(migration_root / 'manifest.json')
    return tuple(sorted(expected, key=lambda item: (item.parts[0], item.name)))


def extract_schema(sql, database):
    if database not in DATABASES:
        raise ValueError('Database is not in the deployment allowlist')
    tables = []
    for stmt in statements(sql):
        if not re.match(r'^CREATE\s+TABLE\s', stmt, re.I):
            continue
        if re.match(r'^CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?(?:`[^`]+`|\w+)\s*\.', stmt, re.I):
            raise ValueError('Qualified table names are not accepted')
        # MySQL 8 disallows display width zero; remove obsolete integer display widths.
        stmt = re.sub(r'\b(tinyint|smallint|mediumint|bigint|int)\(\d+\)', r'\1', stmt, flags=re.I)
        stmt = re.sub(r'\bAUTO_INCREMENT\s*=\s*\d+', '', stmt, flags=re.I)
        stmt = re.sub(r'^CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?', 'CREATE TABLE IF NOT EXISTS ', stmt, flags=re.I)
        tables.append(stmt + ';')
    if not tables:
        raise ValueError(f'No schema tables found for {database}')
    header = f'CREATE DATABASE IF NOT EXISTS `{database}` CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;\nUSE `{database}`;\n'
    return header + '\n\n'.join(tables) + '\n'


def new_private_env(path):
    if path.exists():
        raise ValueError('Refusing to replace existing private environment')
    values = read_env(DEPLOY / 'env' / 'local.env.example')
    values.update(json.loads((DEPLOY / 'images.lock.json').read_text(encoding='utf-8'))['images'])
    for key in ('MYSQL_ROOT_PASSWORD', 'MYSQL_PASSWORD', 'NACOS_DB_PASSWORD', 'SEATA_DB_PASSWORD',
                'REDIS_PASSWORD', 'RABBITMQ_PASSWORD', 'NACOS_PASSWORD', 'QDRANT_API_KEY',
                'DEMO_BUYER_PASSWORD', 'DEMO_MERCHANT_PASSWORD'):
        values[key] = secrets.token_hex(20)
    values['SOURCE_AUTH_ITEM_SECRET'] = secrets.token_hex(32)
    values['NACOS_AUTH_TOKEN'] = __import__('base64').b64encode(secrets.token_bytes(48)).decode()
    values['NACOS_AUTH_IDENTITY_VALUE'] = secrets.token_hex(24)
    values['SEATA_SECURITY_SECRET'] = secrets.token_hex(32)
    values['JWT_PASSWORD'] = secrets.token_hex(20)
    write_env(path, values)


def yaml_write(path, value):
    import yaml
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(yaml.safe_dump(value, allow_unicode=True, sort_keys=False), encoding='utf-8')


def java_config_for_service(java, service, env):
    """Expose the item↔user authority HMAC only to the two services that need it."""
    result = dict(java)
    secret = env.get('SOURCE_AUTH_ITEM_SECRET', '')
    if service == 'item-service':
        result['hm.source-authority.item-client.shared-secret'] = secret
    elif service == 'user-service':
        result['hm.source-authority.client-secrets.item-service'] = secret
        mallwork_secret = env.get('SOURCE_AUTH_MALLWORK_SECRET', '')
        if mallwork_secret:
            if len(mallwork_secret) != 64 or any(char not in '0123456789abcdefABCDEF' for char in mallwork_secret):
                raise ValueError('SOURCE_AUTH_MALLWORK_SECRET must be a 32-byte hex secret')
            result['hm.source-authority.client-secrets.mallwork'] = mallwork_secret
            result['hm.source-authority.mallwork-client-ids'] = ['mallwork']
    return result


def validate_source_authority_secret(env):
    secret = env.get('SOURCE_AUTH_ITEM_SECRET', '')
    if len(secret) != 64 or any(char not in '0123456789abcdefABCDEF' for char in secret):
        raise ValueError('SOURCE_AUTH_ITEM_SECRET must be a 32-byte hex secret; regenerate it if missing')


def secure_runtime(runtime):
    """Keep host traversal private while allowing UID 10001 to read bind inputs.

    Docker mounts bypass the host runtime parents inside containers. Only the
    two files directly consumed by non-root Java and their mounted directory
    need read/traverse permissions for that UID. Env files remain owner-only.
    """
    if os.name == 'nt':
        return
    runtime.parent.chmod(0o700)
    runtime.chmod(0o700)
    for path in runtime.rglob('*'):
        if path.is_file():
            path.chmod(0o600)
    for relative in ('java-config.json', 'secrets/hmall.jks'):
        path = runtime / relative
        if path.is_file():
            path.chmod(0o644)
    secrets_dir = runtime / 'secrets'
    if secrets_dir.is_dir():
        secrets_dir.chmod(0o755)


def prepare(mode, env_file):
    import bcrypt
    import yaml
    if mode not in ('dev-host', 'container', 'linux-test'):
        raise ValueError('Invalid deployment mode')
    env = read_env(env_file)
    env.setdefault('ZMALL_ENABLE_SEATA_DECISION_JOURNAL', '0')
    validate_source_authority_secret(env)
    include_seata_journal = seata_journal_enabled(env)
    required = ('MYSQL_ROOT_PASSWORD', 'MYSQL_PASSWORD', 'NACOS_DB_PASSWORD', 'SEATA_DB_PASSWORD',
                'REDIS_PASSWORD', 'RABBITMQ_PASSWORD', 'NACOS_PASSWORD', 'NACOS_AUTH_TOKEN',
                'NACOS_AUTH_IDENTITY_VALUE', 'QDRANT_API_KEY', 'SEATA_SECURITY_SECRET')
    for key in required:
        if not env.get(key) or env[key] == 'GENERATE':
            raise ValueError(f'Private environment requires {key}; run init-env first')
    if mode == 'dev-host':
        ip = ipaddress.IPv4Address(env.get('DEV_HOST_IP', ''))
        if ip.is_loopback or ip.is_unspecified:
            raise ValueError('DEV_HOST_IP must be a container-reachable Windows IPv4')
    runtime = DEPLOY / 'runtime' / mode
    # Stage complete output; failed input validation must not damage the last configuration.
    stage = runtime.with_name(mode + '.staging')
    runtime.parent.mkdir(parents=True, mode=0o700, exist_ok=True)
    runtime.mkdir(mode=0o700, exist_ok=True)
    stage.mkdir(parents=True, mode=0o700, exist_ok=True)
    if os.name != 'nt':
        runtime.parent.chmod(0o700)
        runtime.chmod(0o700)
        stage.chmod(0o700)
    (stage / 'db').mkdir(exist_ok=True)
    schema_hashes = {}
    undo = (DEPLOY / 'db' / 'undo.sql').read_text(encoding='utf-8')
    for database in DATABASES:
        source = DEPLOY / 'vendor' / f'{database}.sql' if database in ('nacos', 'seata') else ROOT / 'db' / f'{database}.sql'
        if database.startswith('hm-') and not source.is_file():
            source = DEPLOY / 'demo' / 'schemas' / f'{database}.sql'
        if not source.is_file():
            raise ValueError(f'Missing schema input: {source.relative_to(ROOT)}')
        sql = extract_schema(source.read_text(encoding='utf-8-sig'), database)
        if database.startswith('hm-') and not re.search(r'CREATE TABLE IF NOT EXISTS `undo_log`', sql, re.I):
            sql += undo
        schema_hashes[database] = hashlib.sha256(sql.encode()).hexdigest()
        if database == 'nacos':
            password_hash = bcrypt.hashpw(env['NACOS_PASSWORD'].encode(), bcrypt.gensalt()).decode()
            # Only fresh official admin account, no existing account/role dump.
            sql += f"INSERT IGNORE INTO users(username,password,enabled) VALUES ('nacos','{password_hash}',1);\n"
            sql += "INSERT IGNORE INTO roles(username,role) VALUES ('nacos','ROLE_ADMIN');\n"
        if database == 'seata':
            for key in ('AsyncCommitting', 'RetryCommitting', 'RetryRollbacking', 'TxTimeoutCheck'):
                sql += f"INSERT IGNORE INTO distributed_lock(lock_key,lock_value,expire) VALUES ('{key}',' ',0);\n"
        (stage / 'db' / f'{database}.sql').write_text(sql, encoding='utf-8')
    (stage / 'db' / 'manifest.json').write_text(json.dumps(schema_hashes, indent=2), encoding='utf-8')
    # Only reviewed forward migrations are shipped. Preflight SQL and the
    # superseded source-authority migration remain out. Seata TC triggers are
    # staged only when the operator explicitly opts in.
    stage_approved_migrations(ROOT, stage / 'db', include_seata_journal=include_seata_journal)

    local = mode == 'dev-host'
    ports = connection_ports(mode, env)
    env.setdefault('DEV_MYSQL_PORT', '13306')
    env.setdefault('DEV_REDIS_PORT', '16379')
    addresses = {'MYSQL_HOST': '127.0.0.1' if local else 'mysql', 'REDIS_HOST': '127.0.0.1' if local else 'redis',
                 'RABBITMQ_HOST': '127.0.0.1' if local else 'rabbitmq', 'NACOS_SERVER': '127.0.0.1:8848' if local else 'nacos:8848',
                 'QDRANT_HOST': '127.0.0.1' if local else 'qdrant'}
    uploads = env.get('UPLOADS_HOST_DIR') or (ROOT / 'zmall-nginx/html/uploads').as_posix()
    if not Path(uploads).is_absolute():
        uploads = (ROOT / uploads).resolve().as_posix()
    Path(uploads).mkdir(parents=True, exist_ok=True)
    common = {**addresses, **ports, 'REDIS_DB': '0', 'REDIS_PASSWORD': env['REDIS_PASSWORD'],
              'RABBITMQ_PORT': '5672', 'RABBITMQ_USERNAME': 'zmall', 'RABBITMQ_PASSWORD': env['RABBITMQ_PASSWORD'],
              'RABBITMQ_VHOST': '/hmall', 'QDRANT_PORT': '6333', 'QDRANT_API_KEY': env['QDRANT_API_KEY'],
              'MYSQL_USERNAME': 'zmall', 'MYSQL_PASSWORD': env['MYSQL_PASSWORD'],
              'MYSQL_DATABASE': 'hm-item', 'NACOS_USERNAME': 'nacos', 'NACOS_PASSWORD': env['NACOS_PASSWORD'],
              'NACOS_REGISTER_IP': env['DEV_HOST_IP'] if local else '',
              'NGINX_UPLOADS_ROOT': uploads if local else '/srv/uploads', 'NGINX_UPLOADS_URL_PREFIX': '/uploads',
              'NGINX_EXTERNAL_BASE_URL': 'http://127.0.0.1:18080' if local else 'http://nginx:18080'}
    for name, port in (('ai-models', 9000), ('ai-outfit', 9001)):
        # Explicit per-service allowlist from Settings; never wholesale-copy .env files.
        config = ROOT / f'zmall-ai/{name}/app/core/config.py'
        fields = {m.upper() for m in re.findall(r'^    ([a-z][a-z0-9_]*):', config.read_text(encoding='utf-8'), re.M)}
        python_env = {k: v for k, v in common.items() if k in fields}
        python_env['PORT'] = str(port)
        for k in ('LLM_API_KEY', 'LLM_API_URL', 'LLM_MODEL', 'LLM_TEXT_MODEL', 'LLM_VISION_MODEL',
                  'QWEN_API_URL', 'QWEN_API_KEY', 'QWEN_VTON_MODEL', 'QWEN_VTON_API_URL', 'QWEN_VTON_API_KEY',
                  'EMBED_API_KEY', 'EMBED_API_URL', 'WEATHER_API_KEY', 'ANYSEARCH_API_KEY',
                  'OSS_ENDPOINT', 'OSS_ACCESS_KEY_ID', 'OSS_ACCESS_KEY_SECRET', 'OSS_BUCKET_NAME', 'PROXY_URL'):
            value = env.get(name.upper().replace('-', '_') + '_' + k, env.get(k, ''))
            if k in fields and value:
                python_env[k] = value
        write_env(stage / f'{name}.env', python_env)

    secret_dir = runtime / 'secrets'
    secret_dir.mkdir(parents=True, exist_ok=True)
    keystore = secret_dir / 'hmall.jks'
    if not keystore.exists():
        if env.get('JWT_KEYSTORE_HOST'):
            shutil.copy2(env['JWT_KEYSTORE_HOST'], keystore)
        else:
            password_file = stage / 'key-password.txt'
            password_file.write_text(env['JWT_PASSWORD'], encoding='utf-8')
            try:
                keytool = shutil.which('keytool')
                if not keytool:
                    raise ValueError('keytool is required to generate an isolated JWT keystore')
                result = subprocess.run([keytool, '-genkeypair', '-alias', env.get('JWT_ALIAS', 'hmall'),
                    '-keyalg', 'RSA', '-keysize', '2048', '-validity', '3650', '-storetype', 'JKS',
                    '-keystore', str(keystore), '-storepass:file', str(password_file),
                    '-keypass:file', str(password_file), '-dname', 'CN=ZMall Development', '-noprompt'],
                    capture_output=True, timeout=30)
                if result.returncode:
                    raise ValueError('JWT key generation failed; check keytool availability')
            finally:
                password_file.unlink(missing_ok=True)
    build_resources()
    gateway_defaults = yaml.safe_load((DEPLOY / 'build-resources/hm-gateway/src/main/resources/application.yaml').read_text(encoding='utf-8'))
    java = {
        'spring.cloud.nacos.server-addr': addresses['NACOS_SERVER'],
        'spring.cloud.nacos.username': 'nacos', 'spring.cloud.nacos.password': env['NACOS_PASSWORD'],
        'spring.cloud.nacos.config.server-addr': addresses['NACOS_SERVER'],
        'spring.cloud.nacos.discovery.server-addr': addresses['NACOS_SERVER'],
        'spring.cloud.nacos.config.username': 'nacos', 'spring.cloud.nacos.config.password': env['NACOS_PASSWORD'],
        'spring.cloud.nacos.discovery.username': 'nacos', 'spring.cloud.nacos.discovery.password': env['NACOS_PASSWORD'],
        'hm.db.host': addresses['MYSQL_HOST'], 'hm.db.port': int(ports['MYSQL_PORT']), 'hm.db.pw': env['MYSQL_PASSWORD'],
        'hm.upload.base-path': uploads if local else '/srv/uploads',
        'spring.data.redis.host': addresses['REDIS_HOST'], 'spring.data.redis.port': int(ports['REDIS_PORT']),
        'spring.data.redis.password': env['REDIS_PASSWORD'], 'spring.data.redis.database': 0,
        'spring.redis.host': addresses['REDIS_HOST'], 'spring.redis.password': env['REDIS_PASSWORD'],
        'spring.redis.port': int(ports['REDIS_PORT']), 'spring.redis.database': 0,
        'spring.rabbitmq.host': addresses['RABBITMQ_HOST'], 'spring.rabbitmq.username': 'zmall',
        'spring.rabbitmq.password': env['RABBITMQ_PASSWORD'], 'spring.rabbitmq.virtual-host': '/hmall',
        'spring.mvc.pathmatch.matching-strategy': 'ant_path_matcher',
        'spring.cloud.sentinel.transport.dashboard': '',
        # Also override IDE-run Gateway routes; source resources remain untouched.
        'spring.cloud.gateway.routes': gateway_defaults['spring']['cloud']['gateway']['routes'],
        'server.tomcat.threads.max': 100, 'server.tomcat.threads.min-spare': 10,
        'management.endpoints.web.exposure.include': 'health,info', 'management.endpoint.health.show-details': 'never',
        'management.health.elasticsearch.enabled': False,
        'seata.tx-service-group': 'zmall_tx_group', 'seata.config.type': 'file',
        'seata.service.vgroup-mapping.zmall_tx_group': 'default',
        'seata.registry.type': 'nacos', 'seata.registry.nacos.server-addr': addresses['NACOS_SERVER'],
        'seata.registry.nacos.application': 'seata-server', 'seata.registry.nacos.group': 'SEATA_GROUP',
        'seata.registry.nacos.cluster': 'default', 'seata.registry.nacos.username': 'nacos',
        'seata.registry.nacos.password': env['NACOS_PASSWORD'],
        'hm.jwt.location': 'file:' + keystore.resolve().as_posix() if local else 'file:/run/secrets/hmall.jks',
        'hm.jwt.alias': env.get('JWT_ALIAS', 'hmall'), 'hm.jwt.password': env.get('JWT_PASSWORD', ''),
    }
    if local:
        java['spring.cloud.nacos.discovery.ip'] = env['DEV_HOST_IP']
    (stage / 'java-config.json').write_text(json.dumps(java, ensure_ascii=False), encoding='utf-8')
    java_env = {'SPRING_PROFILES_ACTIVE': 'docker', 'SPRING_APPLICATION_JSON': json.dumps(java, ensure_ascii=False),
                'NACOS_SERVER': addresses['NACOS_SERVER'], 'NACOS_USERNAME': 'nacos', 'NACOS_PASSWORD': env['NACOS_PASSWORD'],
                'REDIS_HOST': addresses['REDIS_HOST'], 'REDIS_PORT': ports['REDIS_PORT'], 'REDIS_PASSWORD': env['REDIS_PASSWORD'],
                'RABBITMQ_HOST': addresses['RABBITMQ_HOST'], 'RABBITMQ_PASSWORD': env['RABBITMQ_PASSWORD']}
    for service in ('item-service', 'user-service'):
        service_env = dict(java_env)
        service_env['SPRING_APPLICATION_JSON'] = json.dumps(
            java_config_for_service(java, service, env), ensure_ascii=False)
        write_env(stage / f'{service}.env', service_env)
    if local:
        java_env['SEATA_IP'] = env['DEV_HOST_IP']
    write_env(stage / 'java.env', java_env)

    # JDBC and shared templates retain Spring placeholders, not rendered app credentials.
    for source in (DEPLOY / 'nacos').glob('*.yaml'):
        target = stage / 'nacos' / source.name
        target.parent.mkdir(exist_ok=True)
        target.write_text(source.read_text(encoding='utf-8'), encoding='utf-8')
    seata = yaml.safe_load((DEPLOY / 'seata/application.yaml').read_text(encoding='utf-8'))
    seata['seata']['store']['db']['password'] = env['SEATA_DB_PASSWORD']
    seata['seata']['registry']['nacos']['password'] = env['NACOS_PASSWORD']
    yaml_write(stage / 'seata.yaml', seata)
    env.update({'DEPLOY_MODE': mode, 'PROJECT_NAME': PROJECTS[mode],
                'TEST_SUITE': 'main' if local else 'full',
                'UPLOADS_HOST_DIR': uploads, 'GATEWAY_UPSTREAM': 'host.docker.internal:8080' if local else 'gateway:8080',
                'SEATA_IP': env.get('DEV_HOST_IP', '') if local else '', 'RUNTIME_DIR': f'./runtime/{mode}'})
    write_env(stage / 'compose.env', env)
    for path in stage.rglob('*'):
        if path.is_file() and os.name != 'nt':
            path.chmod(0o600)
    runtime.mkdir(parents=True, exist_ok=True)
    # Replace only this mode's generated files. Existing volumes/data are never touched.
    for source in stage.iterdir():
        target = runtime / source.name
        if source.is_dir():
            shutil.copytree(source, target, dirs_exist_ok=True)
        else:
            shutil.copy2(source, target)
    secure_runtime(runtime)
    print(f'Prepared {mode}; private files are under deploy/runtime/{mode}')
    return runtime


def connection_ports(mode, env):
    result = {'MYSQL_PORT': '3306', 'REDIS_PORT': '6379'}
    if mode == 'dev-host':
        for name, default in (('MYSQL', '13306'), ('REDIS', '16379')):
            value = env.get('DEV_' + name + '_PORT', default)
            if not value.isdecimal() or not 1 <= int(value) <= 65535:
                raise ValueError('Invalid development middleware port')
            result[name + '_PORT'] = str(int(value))
    return result


def build_resources():
    """Keep runtime config out of images; retain non-secret application defaults."""
    import yaml
    for service, (module, port) in SERVICES.items():
        source = ROOT / 'zmall' / module / 'src/main/resources'
        app_file = next((p for p in (source / 'application.yaml', source / 'application.yml') if p.exists()), None)
        using_demo = app_file is None
        if using_demo:
            # Public defaults already include split HTTP / WebSocket routes.
            demo_file = DEPLOY / 'demo' / 'apps' / f'{module}.yaml'
            if not demo_file.is_file():
                raise ValueError(f'Missing demo application defaults: {module}')
            app_file = demo_file
        data = yaml.safe_load(app_file.read_text(encoding='utf-8'))
        def clean(obj):
            if isinstance(obj, dict):
                return {k: ('' if re.search(r'password|secret|access.key|api.key|^pw$', str(k), re.I) else clean(v)) for k, v in obj.items()}
            if isinstance(obj, list):
                return [clean(v) for v in obj]
            if isinstance(obj, str):
                return obj.replace('192.168.59.128:8848', 'nacos:8848').replace('192.168.59.128', 'mysql')
            return obj
        data = clean(data)
        if service == 'gateway' and not using_demo:
            routes = data['spring']['cloud']['gateway']['routes']
            for route in list(routes):
                if route['uri'].startswith('lb://') and any('/ws/' in p for p in route.get('predicates', [])):
                    paths = route['predicates'][0].removeprefix('Path=').split(',')
                    routes.insert(0, {'id': route['id'] + '-ws', 'uri': route['uri'].replace('lb://', 'lb:ws://'),
                                      'predicates': ['Path=' + ','.join(p for p in paths if p.startswith('/ws/'))]})
                    route['predicates'] = ['Path=' + ','.join(p for p in paths if not p.startswith('/ws/'))]
        target = DEPLOY / 'build-resources' / module / 'src/main/resources'
        yaml_write(target / 'application.yaml', data)
        # Discovery/config starter reads this before application.yaml.
        bootstrap = {'spring': {'application': {'name': service}, 'cloud': {'nacos': {
            'server-addr': '${NACOS_SERVER:nacos:8848}', 'username': '${NACOS_USERNAME:nacos}', 'password': '${NACOS_PASSWORD:}',
            'config': {'file-extension': 'yaml', 'shared-configs': [
                {'data-id': f'shared-{name}.yaml'} for name in (('log', 'redis') if service == 'gateway' else ('jdbc', 'log', 'swagger', 'seata', 'rabbitmq', 'redis'))]}}}}}
        if service == 'dashboard-service':
            bootstrap['spring']['cloud']['nacos']['config']['shared-configs'] = [{'data-id': 'shared-log.yaml'}]
        yaml_write(target / 'bootstrap.yml', bootstrap)
    for module in ('hm-common', 'hm-api', *[v[0] for v in SERVICES.values()]):
        source = ROOT / 'zmall' / module / 'src/main/resources'
        if not source.exists():
            continue
        for file in source.rglob('*'):
            if file.is_file() and (file.suffix == '.lua' or file.name == 'spring.factories'):
                target = DEPLOY / 'build-resources' / module / 'src/main/resources' / file.relative_to(source)
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(file, target)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--mode', choices=('dev-host', 'container', 'linux-test'), default='dev-host')
    parser.add_argument('--env-file', type=Path, default=DEPLOY / 'env/local.env')
    parser.add_argument('--init-env', action='store_true')
    args = parser.parse_args()
    try:
        if args.init_env:
            new_private_env(args.env_file)
            print('Private environment generated; set DEV_HOST_IP and JWT fields before prepare.')
        else:
            prepare(args.mode, args.env_file)
    except (ValueError, FileNotFoundError, ImportError) as exc:
        parser.exit(1, f'Preparation failed: {exc}\n')

