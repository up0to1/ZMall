"""Read-only migration inventory/status. Uses the existing checksum ledger; no SQL execution of migrations."""
import argparse
from datetime import datetime
import hashlib
import json
from pathlib import Path
import re
import sys
import types

ROOT = Path(__file__).resolve().parents[2]
HEX = re.compile(r'[0-9a-f]{64}')
UTC_TIMESTAMP = re.compile(r'[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z')
# Explicitly reviewed data cutovers, separate from the DDL plan. Never accept a
# wildcard data:* prefix: new markers require review of their actual writer.
DATA_MIGRATION_KEYS = ('data:legacy-wallet-opening-v1',)


def load_policy(root):
    """Load the existing preparer's allowlist without creating bytecode or runtime files."""
    path = Path(root) / 'deploy/scripts/prepare.py'
    module = types.ModuleType('version_prepare')
    module.__file__ = str(path)
    exec(compile(path.read_bytes(), str(path), 'exec'), module.__dict__)
    return module


def digest(path, ledger=False):
    # Exactly the two existing contracts: staging hashes bytes; init_db hashes
    # read_text(utf-8-sig).encode(), including Python universal newline conversion.
    content = path.read_text(encoding='utf-8-sig').encode() if ledger else path.read_bytes()
    return hashlib.sha256(content).hexdigest()


def build_manifest(root):
    root = Path(root)
    policy = load_policy(root)
    entries = []
    registered = set()
    for order, (database, filename, source) in enumerate(policy.approved_migration_sources(root, include_seata_journal=True), 1):
        registered.add(source)
        entries.append({
            'order': order, 'database': database,
            'path': source.relative_to(root).as_posix(),
            'ledger_key': database + ':' + Path(filename).stem,
            'staged_name': filename,
            'registration': ('opt-in' if (database, filename) == policy.SEATA_DECISION_JOURNAL_MIGRATION else 'default'),
            'sha256': digest(source), 'ledger_sha256': digest(source, ledger=True),
        })
    unregistered = [
        {'path': path.relative_to(root).as_posix(), 'registration': 'unregistered', 'sha256': digest(path)}
        for path in sorted((root / 'db/migrations').rglob('*.sql'))
        if path not in registered
    ]
    releases = policy.schema_releases({entry['ledger_key']: entry['ledger_sha256'] for entry in entries})
    return {'format': 1, 'ledger_table': 'seata.zmall_deploy_migrations',
            'schema_releases': [{'version': version, 'ledger_key': key, 'checksum': checksum,
                                 'requires_through': required[-1][0]}
                                for version, key, checksum, required in releases],
            'databases': list(policy.DATABASES), 'migrations': entries, 'unregistered': unregistered}


def validate_ledger(rows):
    if not isinstance(rows, list):
        raise ValueError('Invalid ledger')
    result = {}
    for row in rows:
        if not isinstance(row, dict):
            raise ValueError('Invalid ledger')
        key, checksum = row.get('database_name'), row.get('checksum')
        if (not isinstance(key, str) or not key or len(key) > 64 or key in result
                or not isinstance(checksum, str) or not HEX.fullmatch(checksum)):
            raise ValueError('Invalid ledger')
        if 'applied_at' in row:
            applied_at = row['applied_at']
            if not isinstance(applied_at, str) or not UTC_TIMESTAMP.fullmatch(applied_at):
                raise ValueError('Invalid ledger timestamp')
            # Regex enforces exact ASCII UTC syntax; parsing rejects impossible
            # dates, zero dates and out-of-range times without echoing input.
            try:
                datetime.strptime(applied_at, '%Y-%m-%dT%H:%M:%SZ')
            except ValueError:
                raise ValueError('Invalid ledger timestamp') from None
        result[key] = checksum
    return result


def baseline_hashes(folder, databases):
    if folder is None:
        return None
    values = json.loads((Path(folder) / 'manifest.json').read_text(encoding='utf-8'))
    if (not isinstance(values, dict) or set(values) != set(databases)
            or any(not isinstance(v, str) or not HEX.fullmatch(v) for v in values.values())):
        raise ValueError('Invalid prepared baseline manifest')
    # Do not hash generated SQL: Nacos authentication seeds and Seata locks are
    # appended AFTER prepare computes these baseline schema checksums.
    return values


def runtime_bundle_matches(folder, manifest, include_opt_in):
    """Read existing stage_approved_migrations output; never restage or repair it."""
    migration_root = Path(folder) / 'migrations'
    expected = {entry['database'] + '/' + entry['staged_name']: entry['sha256']
                for entry in manifest['migrations']
                if entry['registration'] == 'default' or include_opt_in}
    try:
        staged = json.loads((migration_root / 'manifest.json').read_text(encoding='utf-8'))
        if staged != {'format': 1, 'files': expected}:
            return False
        actual = {p.relative_to(migration_root).as_posix(): digest(p)
                  for p in migration_root.rglob('*.sql')}
        return actual == expected
    except (OSError, ValueError):
        return False


def data_expectations(source_manifest, databases):
    if source_manifest is None:
        return {}
    # import_legacy_data.execute_import records SHA256 of the exact manifest
    # bytes, not its canonical JSON, SQL content, marker name or current balances.
    raw = Path(source_manifest).read_bytes()
    manifest = json.loads(raw.decode('utf-8-sig'))
    if not isinstance(manifest, dict) or manifest.get('format_version') != 1:
        raise ValueError('Invalid trusted source manifest')
    entries = manifest.get('sources')
    if not isinstance(entries, list) or len(entries) != len(databases):
        raise ValueError('Invalid trusted source manifest')
    seen = set()
    for entry in entries:
        if not isinstance(entry, dict):
            raise ValueError('Invalid trusted source manifest')
        db = entry.get('database')
        checksum = entry.get('sha256')
        size = entry.get('bytes')
        if (not isinstance(db, str) or db not in databases or db in seen
                or entry.get('file') != db + '.sql' or type(size) is not int or size < 0
                or not isinstance(checksum, str) or not HEX.fullmatch(checksum)):
            raise ValueError('Invalid trusted source manifest')
        seen.add(db)
    return {'data:legacy-wallet-opening-v1': hashlib.sha256(raw).hexdigest()}


def status(root, manifest, ledger=None, runtime_db=None, include_opt_in=False, trusted_source_manifest=None):
    current = build_manifest(root)
    issues = []
    if current != manifest:
        issues.append('manifest-drift')
    known = ledger is not None
    applied = validate_ledger(ledger) if known else {}
    applied_times = {row['database_name']: row.get('applied_at') for row in ledger or []}
    baseline = baseline_hashes(runtime_db, current['databases'])
    if runtime_db is not None and not runtime_bundle_matches(runtime_db, current, include_opt_in):
        issues.append('runtime-bundle-drift')

    def state(key, expected):
        if not known:
            return 'unknown'
        if key not in applied:
            return 'pending'
        if expected is None:
            return 'unverifiable'
        if applied[key] != expected:
            if 'ledger-checksum-drift' not in issues:
                issues.append('ledger-checksum-drift')
            return 'checksum-drift'
        return 'applied'

    baselines = [{'database': db, 'state': state(db, baseline[db] if baseline else None),
                  'applied_at': applied_times.get(db),
                  'expected_checksum': baseline[db] if baseline else None}
                 for db in current['databases']]
    if known and baseline is None:
        issues.append('baseline-unavailable')
    entries = []
    gap = False
    for entry in current['migrations']:
        selected = entry['registration'] == 'default' or include_opt_in
        entry = dict(entry, selected=selected, state=state(entry['ledger_key'], entry['ledger_sha256']),
                     applied_at=applied_times.get(entry['ledger_key']))
        entries.append(entry)
        if entry['registration'] == 'default' and known:
            if entry['state'] != 'applied':
                gap = True
            elif gap and 'applied-after-gap' not in issues:
                issues.append('applied-after-gap')
    recognized = (set(current['databases']) | {entry['ledger_key'] for entry in entries}
                  | {'demo-seed-v1'} | set(DATA_MIGRATION_KEYS))
    releases = []
    for version, key, checksum, required in load_policy(root).schema_releases(
            {entry['ledger_key']: entry['ledger_sha256'] for entry in entries}):
        recognized.add(key)
        release_state = state(key, checksum)
        if release_state == 'applied' and any(applied.get(k) != digest for k, digest in required):
            release_state = 'prerequisite-mismatch'
            issues.append('schema-version-prerequisite-mismatch')
        releases.append({'version': version, 'ledger_key': key, 'state': release_state,
                         'applied_at': applied_times.get(key)})
    unknown_count = len(set(applied) - recognized)
    if unknown_count:
        issues.append('unregistered-ledger')
    seed_state = state('demo-seed-v1', hashlib.sha256(b'demo-seed-v1').hexdigest())
    ddl_complete = (known and not issues and all(b['state'] == 'applied' for b in baselines)
                and all(e['state'] == 'applied' for e in entries if e['selected']))
    expected_data = data_expectations(trusted_source_manifest, current['databases'][:6])
    data_migrations = []
    for key in DATA_MIGRATION_KEYS:
        expected = expected_data.get(key)
        if not known:
            data_state = 'unknown'
        elif key not in applied:
            data_state = 'not-recorded'
        elif expected is None:
            data_state = 'recorded-unverified'
        elif applied[key] != expected:
            data_state = 'checksum-drift'
            issues.append('data-checksum-drift')
        else:
            data_state = 'applied'
        data_migrations.append({'ledger_key': key, 'state': data_state, 'expected_checksum': expected,
                                'applied_at': applied_times.get(key),
                                'checksum_basis': ('trusted-source-manifest-bytes' if expected is not None else 'not-supplied')})
    complete = ddl_complete and not issues
    return {'format': 1, 'ledger_observed': known,
            'schema_version': max((release['version'] for release in releases if release['state'] == 'applied'), default=None),
            'schema_releases': releases,
            'deployment': ('unknown' if not known else 'selected-plan-applied' if complete else 'incomplete'),
            'ddl_complete': ddl_complete, 'data_migrations': data_migrations,
            'data_markers': data_migrations,
            'failure_ledger': 'unsupported-success-only', 'execution_order_evidence': 'not-recorded',
            'baselines': baselines, 'migrations': entries, 'unregistered': current['unregistered'],
            'unregistered_ledger_count': unknown_count, 'demo_seed': seed_state,
            'issues': issues}


def read_live_ledger(manager):
    """Use the existing verified dev-host target and suppressed Docker diagnostics.

    Credentials stay inside the MySQL container. Only three metadata fields are
    selected; no business rows, SQL source or exception details are returned.
    """
    try:
        container = manager.verify_devhost_mysql()
        sql = ("SET SESSION time_zone='+00:00';\n"
               "START TRANSACTION READ ONLY;\n"
               "SELECT COUNT(*) FROM information_schema.tables "
               "WHERE table_schema='seata' AND table_name='zmall_deploy_migrations';\n"
               "SELECT database_name,checksum,DATE_FORMAT(applied_at, '%Y-%m-%dT%H:%i:%sZ') "
               "FROM seata.zmall_deploy_migrations ORDER BY database_name;\n"
               "COMMIT;\n")
        output = manager.run(
            ['docker', 'exec', '-i', container, 'sh', '-c',
             'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql --user=root --batch --skip-column-names --raw'],
            input=sql, timeout=30)
        lines = output.splitlines()
        if not lines or lines[0] != '1':
            raise ValueError('Ledger unavailable')
        rows = []
        for line in lines[1:]:
            columns = line.split('\t')
            if len(columns) != 3:
                raise ValueError('Invalid ledger output')
            rows.append({'database_name': columns[0], 'checksum': columns[1], 'applied_at': columns[2]})
        validate_ledger(rows)
        return rows
    except Exception:
        raise ValueError('Live ledger unavailable; diagnostics suppressed') from None


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('command', choices=('manifest', 'status', 'verify'))
    parser.add_argument('--root', type=Path, default=ROOT)
    parser.add_argument('--manifest', type=Path, help='Reviewed offline manifest; default ROOT/db/version-manifest.json')
    sources = parser.add_mutually_exclusive_group()
    sources.add_argument('--ledger-file', type=Path, help='Offline JSON array of database_name/checksum; snapshot only')
    sources.add_argument('--live', action='store_true', help='Read verified dev-host MySQL only, using existing Docker tooling')
    parser.add_argument('--runtime-db', type=Path, help='Existing prepared db directory, for authoritative baseline checksums')
    parser.add_argument('--trusted-source-manifest', type=Path,
                        help='Optional trusted legacy import source manifest; compare its exact byte SHA256 to the data marker')
    parser.add_argument('--include-seata-journal', action='store_true', help='Select opt-in journal for completeness checks; never applies SQL')
    args = parser.parse_args(argv)
    try:
        if args.command == 'manifest':
            if args.live or args.ledger_file or args.runtime_db or args.trusted_source_manifest:
                raise ValueError('Manifest is offline only')
            result = build_manifest(args.root)
            code = 0
        else:
            manifest = json.loads((args.manifest or args.root / 'db/version-manifest.json').read_text(encoding='utf-8'))
            ledger = None
            source = 'not-observed'
            runtime_db = args.runtime_db
            if args.ledger_file:
                ledger = json.loads(args.ledger_file.read_text(encoding='utf-8'))
                source = 'offline-snapshot'
            elif args.live:
                # Imports remain lazy: manifest/status/verify offline are stdlib only.
                sys.dont_write_bytecode = True
                sys.path.insert(0, str(args.root / 'deploy/scripts'))
                from manage import Manager
                manager = Manager('dev-host')
                ledger = read_live_ledger(manager)
                runtime_db = runtime_db or manager.runtime / 'db'
                source = 'live-dev-host'
            result = status(args.root, manifest, ledger, runtime_db, args.include_seata_journal,
                            trusted_source_manifest=args.trusted_source_manifest)
            result['ledger_source'] = source
            code = int(bool(result['issues']))
            if args.command == 'verify' and ledger is not None and result['deployment'] != 'selected-plan-applied':
                code = 1
        print(json.dumps(result, ensure_ascii=True, indent=2))
        return code
    except Exception:
        # Includes dependency/config/decoding/Docker failures. Exception values
        # may contain secrets or business data; never interpolate them.
        print(json.dumps({'error': 'version-input-or-ledger-unavailable', 'details': 'suppressed'}))
        return 2


if __name__ == '__main__':
    raise SystemExit(main())
