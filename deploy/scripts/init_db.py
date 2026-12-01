"""Initialize only the isolated Compose MySQL; never execute original dumps."""
import hashlib
import json
import os
import re
from pathlib import Path

import pymysql
import prepare
from prepare import DATABASES, statements


SEATA_DECISION_JOURNAL_VERSION = 'seata:20261014_02c_seata_decision_journal'
SEATA_JOURNAL_TABLE = 'mallwork_global_decision'
SEATA_JOURNAL_TRIGGERS = {'mallwork_tc_decision_insert', 'mallwork_tc_decision_update'}


def _normalize_sql_fragment(value):
    value = str(value).replace("\\'", "'").replace('`', '').lower()
    value = re.sub(r"_(?:utf8mb4|ascii)(?=')", '', value)
    return ''.join(value.split())


def _strip_outer_parentheses(value):
    value = value.strip()
    while value.startswith('(') and value.endswith(')'):
        depth = 0
        quote = None
        wraps_whole = True
        for index, char in enumerate(value):
            if quote:
                if char == quote and (index == 0 or value[index - 1] != '\\'):
                    quote = None
                continue
            if char in "'\"":
                quote = char
            elif char == '(':
                depth += 1
            elif char == ')':
                depth -= 1
                if depth == 0 and index != len(value) - 1:
                    wraps_whole = False
                    break
        if not wraps_whole:
            break
        value = value[1:-1].strip()
    return value


def _seata_journal_expected_statements(migration_sql):
    expected = {}
    for statement in statements(migration_sql):
        match = re.match(r'CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?`?([A-Za-z0-9_]+)`?',
                         statement, re.I)
        if match:
            name = match.group(1)
            if name == SEATA_JOURNAL_TABLE:
                expected[name] = statement
            continue
        match = re.match(r'CREATE\s+TRIGGER\s+`?([A-Za-z0-9_]+)`?', statement, re.I)
        if match and match.group(1) in SEATA_JOURNAL_TRIGGERS:
            expected[match.group(1)] = statement
    if set(expected) != {SEATA_JOURNAL_TABLE, *SEATA_JOURNAL_TRIGGERS}:
        raise ValueError('Seata decision journal migration does not match the reviewed object set')
    return expected


def _seata_journal_object_name(statement):
    table = re.match(r'CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?`?([A-Za-z0-9_]+)`?', statement, re.I)
    if table and table.group(1) == SEATA_JOURNAL_TABLE:
        return table.group(1)
    trigger = re.match(r'CREATE\s+TRIGGER\s+`?([A-Za-z0-9_]+)`?', statement, re.I)
    if trigger and trigger.group(1) in SEATA_JOURNAL_TRIGGERS:
        return trigger.group(1)
    return None


def _verify_existing_seata_journal_table(cursor):
    cursor.execute(
        "SELECT engine FROM information_schema.tables "
        "WHERE table_schema='seata' AND table_name=%s", (SEATA_JOURNAL_TABLE,)
    )
    table = cursor.fetchone()
    if not table or table[0].lower() != 'innodb':
        raise ValueError('Existing Seata decision journal table does not match the approved migration')

    cursor.execute(
        "SELECT column_name,data_type,column_type,is_nullable,column_default,character_set_name,"
        "collation_name,datetime_precision FROM information_schema.columns "
        "WHERE table_schema='seata' AND table_name=%s ORDER BY ordinal_position", (SEATA_JOURNAL_TABLE,)
    )
    columns = cursor.fetchall()
    expected = [
        ('xid', 'varchar', 'varchar(128)', 'NO', None, 'ascii', 'ascii_bin', None),
        ('decision', 'varchar', 'varchar(16)', 'NO', None, 'ascii', 'ascii_bin', None),
        ('seata_status', 'tinyint', 'tinyint', 'NO', None, None, None, None),
        ('application_id', 'varchar', 'varchar(32)', 'YES', None, None, None, None),
        ('decided_at', 'datetime', 'datetime(6)', 'NO', 'CURRENT_TIMESTAMP(6)', None, None, 6),
    ]
    normalized_columns = []
    for row in columns:
        name, data_type, column_type, nullable, default, charset, collation, precision = row
        if name in ('xid', 'decision'):
            normalized_columns.append((name, data_type, column_type, nullable, default, charset, collation, precision))
        else:
            normalized_columns.append((name, data_type, column_type, nullable,
                                       _normalize_sql_fragment(default) if default is not None else None,
                                       None, None, precision))
    expected_normalized = [
        row[:4] + (_normalize_sql_fragment(row[4]) if row[4] is not None else None,) + row[5:]
        for row in expected
    ]
    if normalized_columns != expected_normalized:
        raise ValueError('Existing Seata decision journal table does not match the approved migration')

    cursor.execute(
        "SELECT index_name,seq_in_index,column_name,non_unique FROM information_schema.statistics "
        "WHERE table_schema='seata' AND table_name=%s ORDER BY index_name,seq_in_index", (SEATA_JOURNAL_TABLE,)
    )
    indexes = cursor.fetchall()
    if len(indexes) != 1 or tuple(indexes[0]) != ('PRIMARY', 1, 'xid', 0):
        raise ValueError('Existing Seata decision journal indexes do not match the approved migration')

    cursor.execute(
        "SELECT constraint_name,constraint_type,enforced FROM information_schema.table_constraints "
        "WHERE constraint_schema='seata' AND table_name=%s ORDER BY constraint_name", (SEATA_JOURNAL_TABLE,)
    )
    constraints = cursor.fetchall()
    if sorted((row[0], row[1]) for row in constraints) != [
            ('PRIMARY', 'PRIMARY KEY'), ('ck_mallwork_tc_decision', 'CHECK')]:
        raise ValueError('Existing Seata decision journal constraints do not match the approved migration')
    if any(row[0] == 'ck_mallwork_tc_decision' and row[2] != 'YES' for row in constraints):
        raise ValueError('Existing Seata decision journal check is not enforced')

    cursor.execute(
        "SELECT check_clause FROM information_schema.check_constraints "
        "WHERE constraint_schema='seata' AND constraint_name='ck_mallwork_tc_decision'"
    )
    checks = cursor.fetchall()
    expected_check = _normalize_sql_fragment(
        "((decision='COMMITTED') AND (seata_status IN (8,9))) OR "
        "((decision='ROLLED_BACK') AND (seata_status IN (11,13)))"
    )
    actual_check = (_strip_outer_parentheses(_normalize_sql_fragment(checks[0][0])) if checks else None)
    expected_check = _strip_outer_parentheses(expected_check)
    if len(checks) != 1 or actual_check != expected_check:
        raise ValueError('Existing Seata decision journal check does not match the approved migration')


def _verify_existing_seata_trigger(row, statement, expected_name):
    name, schema, table, timing, event, orientation, action = row
    match = re.search(r'\bFOR\s+EACH\s+ROW\s+(BEGIN\b.*\bEND)\s*$', statement, re.I | re.S)
    if not match:
        raise ValueError('Approved Seata decision trigger definition is malformed')
    expected_event = 'INSERT' if expected_name.endswith('_insert') else 'UPDATE'
    if (name != expected_name or schema != 'seata' or table != 'global_table' or timing != 'AFTER'
            or event != expected_event or orientation != 'ROW'
            or _normalize_sql_fragment(action) != _normalize_sql_fragment(match.group(1))):
        raise ValueError('Existing Seata decision trigger does not match the approved migration')


def verify_seata_journal_prerequisites(connection, migration_sql=None):
    """Validate TC schema and recognize only exact partial DDL from the gated migration."""
    with connection.cursor() as cursor:
        cursor.execute('SELECT checksum FROM seata.zmall_deploy_migrations WHERE database_name=%s',
                       (SEATA_DECISION_JOURNAL_VERSION,))
        if cursor.fetchone():
            return set()
        cursor.execute(
            "SELECT table_name FROM information_schema.tables "
            "WHERE table_schema='seata' AND table_name=%s", (SEATA_JOURNAL_TABLE,)
        )
        has_table = bool(cursor.fetchone())
        cursor.execute(
            "SELECT trigger_name,event_object_schema,event_object_table,action_timing,event_manipulation,"
            "action_orientation,action_statement FROM information_schema.triggers "
            "WHERE trigger_schema='seata' AND trigger_name IN (%s,%s)",
            tuple(sorted(SEATA_JOURNAL_TRIGGERS))
        )
        triggers = cursor.fetchall()
        existing = {row[0] for row in triggers}
        if migration_sql is None and has_table:
            raise ValueError('Unledgered Seata decision journal table exists; reconcile it before migration')
        if migration_sql is None and existing:
            raise ValueError('Unledgered Seata decision trigger exists; reconcile it before migration')

        cursor.execute(
            "SELECT column_name FROM information_schema.columns "
            "WHERE table_schema='seata' AND table_name='global_table' "
            "AND column_name IN ('xid','status','application_id')"
        )
        columns = {row[0] for row in cursor.fetchall()}
        if columns != {'xid', 'status', 'application_id'}:
            raise ValueError('Seata decision journal requires the verified 1.5.2 global_table schema')
        if not has_table and not existing:
            return set()
        expected = _seata_journal_expected_statements(migration_sql)
        if has_table:
            _verify_existing_seata_journal_table(cursor)
        for trigger in triggers:
            _verify_existing_seata_trigger(trigger, expected[trigger[0]], trigger[0])
        return ({SEATA_JOURNAL_TABLE} if has_table else set()) | existing


def verify_migration_preconditions(connection, database, filename):
    """Reject legacy values that would be silently changed or invalid under v2.1 constraints."""
    with connection.cursor() as cursor:
        if (database, filename) == ('hm-user', '20261027_01_v21_balance_constraints.sql'):
            cursor.execute('SELECT COALESCE(SUM(balance IS NULL OR balance<0),0) FROM `hm-user`.`user`')
            if cursor.fetchone()[0]:
                raise ValueError('hm-user.user contains NULL or negative balance; manual reconciliation required')
        elif (database, filename) == ('hm-user', '20261108_03_anonymous_user_anchor.sql'):
            cursor.execute("SELECT COUNT(*) FROM `hm-user`.`user` WHERE id=0 AND username='__account_erasure__' "
                           'AND role=1 AND status=0 AND balance=0')
            if cursor.fetchone()[0] == 1:
                return
            cursor.execute("SELECT COUNT(*) FROM `hm-user`.`user` WHERE id=0 OR username='__account_erasure__'")
            if cursor.fetchone()[0]:
                raise ValueError('Anonymous account anchor identity conflicts with an existing user; manual review required')
        elif (database, filename) == ('hm-pay', '20261027_01_v21_pay_reconciliation.sql'):
            cursor.execute(
                'SELECT COALESCE(SUM(biz_order_no IS NULL OR status IS NULL OR status NOT BETWEEN 0 AND 5),0), '
                'COUNT(*)-COUNT(DISTINCT biz_order_no) FROM `hm-pay`.`pay_order`'
            )
            invalid_status, duplicate_keys = cursor.fetchone()
            if invalid_status:
                raise ValueError('hm-pay.pay_order contains NULL or out-of-range pay status; manual reconciliation required')
            if duplicate_keys:
                raise ValueError('hm-pay.pay_order contains duplicate business order keys; verify funds before migration')
        elif (database, filename) == ('hm-item', '20261027_01_v21_inventory_context.sql'):
            cursor.execute('SELECT COUNT(*) FROM `hm-item`.`item` WHERE catalog_revision<0')
            if cursor.fetchone()[0]:
                raise ValueError('hm-item.item contains negative catalog revision')
            cursor.execute('SELECT COUNT(*) FROM `hm-item`.`sku` WHERE revision<0')
            if cursor.fetchone()[0]:
                raise ValueError('hm-item.sku contains negative SKU revision')


def verify_no_active_business_sessions(connection):
    """Do not apply multi-schema DDL while app connections may be writing data."""
    business_databases = DATABASES[:6]
    placeholders = ','.join(['%s'] * len(business_databases))
    with connection.cursor() as cursor:
        cursor.execute(
            'SELECT `DB`, `COMMAND`, COUNT(*) FROM information_schema.processlist '
            'WHERE `ID`<>CONNECTION_ID() AND `DB` IN (' + placeholders + ') '
            'GROUP BY `DB`, `COMMAND`', business_databases)
        sessions = cursor.fetchall()
    if sessions:
        raise ValueError('ZMall business database sessions are active; stop application writers before migration')


def staged_migration_plan(folder, include_seata_journal=False):
    """Resolve the reviewed allowlist from the read-only /inputs/db mount."""
    migration_root = Path(folder) / 'migrations'
    manifest_path = migration_root / 'manifest.json'
    if not manifest_path.is_file():
        raise ValueError('Staged migration manifest is missing')
    try:
        manifest = json.loads(manifest_path.read_text(encoding='utf-8'))
    except (OSError, json.JSONDecodeError):
        raise ValueError('Staged migration manifest is invalid') from None
    if not isinstance(manifest, dict) or manifest.get('format') != 1 or not isinstance(manifest.get('files'), dict):
        raise ValueError('Staged migration manifest is invalid')

    approved = list(prepare.APPROVED_MIGRATIONS)
    if include_seata_journal:
        approved.append(prepare.SEATA_DECISION_JOURNAL_MIGRATION)
    expected = {Path(database) / filename for database, filename in approved}
    staged = {path.relative_to(migration_root) for path in migration_root.rglob('*.sql')}
    if staged - expected:
        raise ValueError('Unapproved staged migration exists')
    if expected - staged:
        raise ValueError('Missing staged approved migration')
    expected_hash_keys = {path.as_posix() for path in expected}
    if set(manifest['files']) != expected_hash_keys:
        raise ValueError('Staged migration manifest does not match the reviewed allowlist')

    plan = []
    for database, filename in approved:
        relative = Path(database) / filename
        path = migration_root / relative
        digest = hashlib.sha256(path.read_bytes()).hexdigest()
        if manifest['files'].get(relative.as_posix()) != digest:
            raise ValueError('Staged migration checksum mismatch')
        plan.append((database, path))
    return tuple(plan)


def record_schema_releases(cursor, migration_hashes):
    for _, key, checksum, required in prepare.schema_releases(migration_hashes):
        for dependency, expected in required:
            cursor.execute('SELECT checksum FROM seata.zmall_deploy_migrations WHERE database_name=%s', (dependency,))
            if cursor.fetchone() != (expected,):
                raise ValueError('Global schema version has a missing or changed migration')
        cursor.execute('INSERT IGNORE INTO seata.zmall_deploy_migrations(database_name,checksum) VALUES (%s,%s)',
                       (key, checksum))
        cursor.execute('SELECT checksum FROM seata.zmall_deploy_migrations WHERE database_name=%s', (key,))
        if cursor.fetchone() != (checksum,):
            raise ValueError('Global schema version checksum changed')


def initialize(connection, folder, env):
    include_seata_journal = prepare.seata_journal_enabled(env)
    migration_plan = staged_migration_plan(folder, include_seata_journal=include_seata_journal)
    manifest = json.loads((folder / 'manifest.json').read_text(encoding='utf-8'))
    with connection.cursor() as cursor:
        cursor.execute('CREATE DATABASE IF NOT EXISTS seata CHARACTER SET utf8mb4')
        cursor.execute('CREATE TABLE IF NOT EXISTS seata.zmall_deploy_migrations '
                       '(database_name VARCHAR(64) PRIMARY KEY, checksum CHAR(64) NOT NULL, '
                       'applied_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP)')
        for database in DATABASES:
            cursor.execute('SELECT checksum FROM seata.zmall_deploy_migrations WHERE database_name=%s', (database,))
            row = cursor.fetchone()
            if row:
                if row[0] != manifest[database]:
                    raise ValueError(f'{database}: schema changed; explicit migration required')
                continue
            cursor.execute('SELECT table_name FROM information_schema.tables WHERE table_schema=%s '
                           "AND table_name <> 'zmall_deploy_migrations' LIMIT 1", (database,))
            if cursor.fetchone():
                raise ValueError(f'{database}: refuses to adopt a nonempty, unversioned database')
            for stmt in statements((folder / f'{database}.sql').read_text(encoding='utf-8')):
                cursor.execute(stmt)
            cursor.execute('INSERT INTO seata.zmall_deploy_migrations(database_name,checksum) VALUES (%s,%s)',
                           (database, manifest[database]))
            print(f'Initialized schema: {database}')
        accounts = {'zmall': (env['MYSQL_PASSWORD'], DATABASES[:6]),
                    'nacos': (env['NACOS_DB_PASSWORD'], ('nacos',)),
                    'seata': (env['SEATA_DB_PASSWORD'], ('seata',))}
        for user, (password, databases) in accounts.items():
            cursor.execute('CREATE USER IF NOT EXISTS %s@%s IDENTIFIED BY %s', (user, '%', password))
            # Existing credentials are not silently rotated on repeat initialization.
            for database in databases:
                cursor.execute(f'GRANT ALL PRIVILEGES ON `{database}`.* TO %s@%s', (user, '%'))
        migration_root = folder / 'migrations'
        approved_paths = {
            Path(database) / filename
            for database, filename in ((database, path.name) for database, path in migration_plan)
        }
        staged_paths = {
            path.relative_to(migration_root)
            for path in migration_root.glob('*/*.sql')
        }
        unexpected = staged_paths - approved_paths
        if unexpected:
            raise ValueError('Unapproved migration files present in deployment input')
        migration_hashes = {}
        for database, migration_source in migration_plan:
            filename = migration_source.name
            migration = migration_root / database / filename
            if not migration.is_file():
                raise ValueError(f'Missing approved migration: {database}/{filename}')
            version = database + ':' + migration.stem
            content = migration.read_text(encoding='utf-8-sig')
            checksum = hashlib.sha256(content.encode()).hexdigest()
            migration_hashes[version] = checksum
            cursor.execute('SELECT checksum FROM seata.zmall_deploy_migrations WHERE database_name=%s', (version,))
            existing = cursor.fetchone()
            if existing:
                if existing[0] != checksum:
                    raise ValueError('Previously applied migration changed')
                continue
            verify_migration_preconditions(connection, database, filename)
            resume_objects = set()
            if (database, filename) == prepare.SEATA_DECISION_JOURNAL_MIGRATION:
                resume_objects = verify_seata_journal_prerequisites(connection, content)
            cursor.execute(f'USE `{database}`')
            for statement in statements(content):
                if ((database, filename) == prepare.SEATA_DECISION_JOURNAL_MIGRATION
                        and _seata_journal_object_name(statement) in resume_objects):
                    continue
                cursor.execute(statement)
            cursor.execute('INSERT INTO seata.zmall_deploy_migrations(database_name,checksum) VALUES (%s,%s)', (version, checksum))
            print('Applied additive migration: ' + version)
        record_schema_releases(cursor, migration_hashes)
        cursor.execute("SELECT checksum FROM seata.zmall_deploy_migrations WHERE database_name='demo-seed-v1'")
        if not cursor.fetchone() and env.get('DEMO_BUYER_PASSWORD') and env.get('DEMO_MERCHANT_PASSWORD'):
            # Password hashing is required only when an explicitly configured demo seed runs.
            from seed_demo import seed
            seed(cursor, env)
            cursor.execute("INSERT INTO seata.zmall_deploy_migrations(database_name,checksum) VALUES ('demo-seed-v1',%s)",
                           (hashlib.sha256(b'demo-seed-v1').hexdigest(),))
            print('Seeded synthetic demo accounts and catalog')


if __name__ == '__main__':
    connection = pymysql.connect(host='mysql', user='root', password=os.environ['MYSQL_ROOT_PASSWORD'],
                                 charset='utf8mb4', autocommit=True, connect_timeout=10)
    try:
        verify_no_active_business_sessions(connection)
        initialize(connection, Path('/inputs/db'), os.environ)
    finally:
        connection.close()
