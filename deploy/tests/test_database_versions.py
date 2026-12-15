"""Standard-library behavioral tests; no database or deployment writes."""
import contextlib
import importlib.util
import io
import json
import os
from pathlib import Path
import shutil
import sys
import tempfile
import unittest
from unittest.mock import patch

SCRIPT = Path(__file__).resolve().parents[1] / 'scripts/database_versions.py'
REFERENCE = Path(os.environ.get('ZMALL_REFERENCE_ROOT', Path(__file__).resolve().parents[2]))
SHA_ABC = 'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad'


class VersionTests(unittest.TestCase):
    def setUp(self):
        self.assertTrue(SCRIPT.is_file(), 'read-only database version tool is missing')
        spec = importlib.util.spec_from_file_location('database_versions', SCRIPT)
        self.api = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(self.api)
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        scripts = self.root / 'deploy/scripts'
        scripts.mkdir(parents=True)
        shutil.copyfile(REFERENCE / 'deploy/scripts/prepare.py', scripts / 'prepare.py')
        self.policy = self.api.load_policy(self.root)
        migrations = self.root / 'db/migrations'
        migrations.mkdir(parents=True)
        for order, (database, name) in enumerate(
                (*self.policy.APPROVED_MIGRATIONS, self.policy.SEATA_DECISION_JOURNAL_MIGRATION), 1):
            path = migrations / self.policy.migration_relative_path(order, database, name)
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(b'abc')
        (migrations / 'unreviewed.sql').write_bytes(b'not executable')
        self.manifest = self.api.build_manifest(self.root)

    def row(self, index=0, checksum=SHA_ABC):
        return {'database_name': self.manifest['migrations'][index]['ledger_key'], 'checksum': checksum}

    def report(self, ledger=None, **kwargs):
        return self.api.status(self.root, self.manifest, ledger, **kwargs)

    def test_global_version_requires_the_marker_and_each_migration_checksum(self):
        entries = self.manifest['migrations']
        hashes = {entry['ledger_key']: entry['ledger_sha256'] for entry in entries}
        version, marker, digest, required = self.policy.schema_releases(hashes)[0]
        rows = [dict(database_name=key, checksum=checksum) for key, checksum in required]
        record = dict(database_name=marker, checksum=digest)
        self.assertIsNone(self.report(rows)['schema_version'])
        self.assertEqual(self.report(rows + [record])['schema_version'], version)
        inconsistent = self.report(rows[1:] + [record])
        self.assertIsNone(inconsistent['schema_version'])
        self.assertIn('schema-version-prerequisite-mismatch', inconsistent['issues'])

    def test_order_and_same_file_on_two_databases_are_preserved(self):
        entries = self.manifest['migrations']
        self.assertEqual(len(entries), 49)
        self.assertEqual(entries[0]['ledger_key'], 'hm-item:20261014_01_sku_inventory')
        self.assertEqual(entries[8]['ledger_key'], 'hm-trade:20261022_01_connector_nonce')
        self.assertEqual([e['order'] for e in entries], list(range(1, len(entries) + 1)))
        self.assertEqual(entries[18]['ledger_key'], 'hm-item:20261108_01_agent_replenishment_management')
        self.assertEqual(entries[19]['ledger_key'], 'hm-item:20261108_02_agent_command_ledger')
        self.assertEqual(entries[20]['ledger_key'], 'hm-user:20261108_03_anonymous_user_anchor')
        self.assertEqual(entries[21]['ledger_key'], 'hm-user:20261110_01_mallwork_delegated_auth')
        self.assertEqual(entries[22]['ledger_key'], 'hm-social:20261110_02_shop_feed_publish_requests')
        self.assertEqual(entries[23]['ledger_key'], 'hm-social:20261111_01_merchant_governance')
        self.assertEqual(entries[24]['ledger_key'], 'hm-trade:20261111_02_store_packages')
        self.assertEqual(entries[25]['ledger_key'], 'hm-trade:20261111_03_order_inventory_mode')
        self.assertEqual(entries[26]['ledger_key'], 'hm-trade:20261111_04_legacy_stock_release')
        self.assertEqual(entries[27]['ledger_key'], 'hm-item:20261111_05_existing_item_cache_versions')
        self.assertEqual(entries[28]['ledger_key'], 'hm-user:20261130_01_wardrobe_photo_storage')
        self.assertEqual(entries[29]['ledger_key'], 'hm-user:20261130_02_recommendation_events')
        self.assertEqual(entries[30]['ledger_key'], 'hm-cart:20261201_01_cart_business_events')
        self.assertEqual(entries[31]['ledger_key'], 'hm-trade:20261201_02_trade_business_events')
        self.assertEqual(entries[32]['ledger_key'], 'hm-cart:20261207_01_outfit_cart_receipts')
        self.assertEqual(entries[33]['ledger_key'], 'hm-item:20261211_01_item_sync_outbox')
        self.assertEqual(entries[34]['ledger_key'], 'hm-social:20261211_02_review_lifecycle')
        self.assertEqual(entries[35]['ledger_key'], 'hm-trade:20261212_01_order_support')
        self.assertEqual([e['ledger_key'] for e in entries[36:41]], [
            'hm-trade:20261212_02_return_payment_basis',
            'hm-trade:20261212_03_order_return_cases',
            'hm-trade:20261212_04_return_case_receipts',
            'hm-trade:20261212_05_return_case_inventory',
            'hm-trade:20261212_06_return_case_inventory_review',
        ])
        self.assertEqual(entries[0]['sha256'], SHA_ABC)
        self.assertEqual(entries[41]['ledger_key'], 'hm-item:20261214_01_public_image_catalog_feed')
        self.assertEqual(entries[47]['ledger_key'], 'hm-user:20261215_06_freight_wallet')
        self.assertEqual(entries[-1]['registration'], 'opt-in')
        self.assertEqual(self.manifest['unregistered'][0]['path'], 'db/migrations/unreviewed.sql')

    def test_raw_digest_and_ledger_digest_match_existing_runner_semantics(self):
        source = self.root / self.manifest['migrations'][0]['path']
        source.write_bytes(b'\xef\xbb\xbfabc\r\n')
        entry = self.api.build_manifest(self.root)['migrations'][0]
        self.assertNotEqual(entry['sha256'], entry['ledger_sha256'])
        self.assertEqual(entry['ledger_sha256'], 'edeaaff3f1774ad2888673770c6d64097e391bc362d7d6fb34982ddf0efd18cb')

    def test_unknown_is_not_pending_and_opt_in_is_not_selected(self):
        report = self.report()
        self.assertEqual(report['migrations'][0]['state'], 'unknown')
        self.assertFalse(report['migrations'][-1]['selected'])
        self.assertEqual(report['failure_ledger'], 'unsupported-success-only')
        self.assertEqual(report['deployment'], 'unknown')

    def test_empty_known_ledger_is_pending(self):
        self.assertEqual(self.report([])['migrations'][0]['state'], 'pending')

    def test_applied_and_checksum_drift(self):
        report = self.report([self.row(), self.row(1, '0' * 64)])
        self.assertEqual(report['migrations'][0]['state'], 'applied')
        self.assertEqual(report['migrations'][1]['state'], 'checksum-drift')
        self.assertIn('ledger-checksum-drift', report['issues'])

    def test_applied_disabled_opt_in_is_still_verified(self):
        report = self.report([self.row(-1, '0' * 64)])
        self.assertFalse(report['migrations'][-1]['selected'])
        self.assertEqual(report['migrations'][-1]['state'], 'checksum-drift')

    def test_holes_are_reported_without_claiming_historical_execution_order(self):
        report = self.report([self.row(2)])
        self.assertIn('applied-after-gap', report['issues'])
        self.assertEqual(report['execution_order_evidence'], 'not-recorded')

    def test_source_drift_new_files_and_policy_order_are_detected(self):
        (self.root / self.manifest['migrations'][0]['path']).write_bytes(b'edited')
        (self.root / 'db/migrations/new.sql').write_bytes(b'new')
        self.assertIn('manifest-drift', self.report()['issues'])
        (self.root / self.manifest['migrations'][0]['path']).write_bytes(b'abc')
        (self.root / 'db/migrations/new.sql').unlink()
        self.manifest['migrations'][0], self.manifest['migrations'][1] = self.manifest['migrations'][1], self.manifest['migrations'][0]
        self.assertIn('manifest-drift', self.report()['issues'])

    def test_missing_registered_source_fails_closed(self):
        (self.root / self.manifest['migrations'][0]['path']).unlink()
        with self.assertRaises(ValueError):
            self.api.build_manifest(self.root)

    def test_unknown_ledger_content_is_never_echoed(self):
        report = self.report([{'database_name': 'password=private-business-row', 'checksum': '0' * 64}])
        self.assertEqual(report['unregistered_ledger_count'], 1)
        self.assertNotIn('private-business-row', json.dumps(report))
        self.assertIn('unregistered-ledger', report['issues'])

    def test_duplicate_or_invalid_ledger_rows_are_rejected(self):
        for rows in ([self.row(), self.row()], [self.row(checksum='secret')], [{'database_name': 'hm-item'}]):
            with self.subTest(rows=rows), self.assertRaises(ValueError):
                self.report(rows)

    def runtime(self):
        folder = self.root / 'runtime-db'
        folder.mkdir()
        (folder / 'manifest.json').write_text(json.dumps({db: SHA_ABC for db in self.policy.DATABASES}), encoding='utf-8')
        files = {}
        for entry in self.manifest['migrations']:
            if entry['registration'] != 'default':
                continue
            relative = entry['database'] + '/' + entry['staged_name']
            target = folder / 'migrations' / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(b'abc')
            files[relative] = SHA_ABC
        (folder / 'migrations/manifest.json').write_text(json.dumps({'format': 1, 'files': files}), encoding='utf-8')
        return folder

    def test_runtime_bundle_tampering_missing_files_and_unapproved_sql_fail_verification(self):
        folder = self.runtime()
        entry = folder / 'migrations/hm-item/20261014_01_sku_inventory.sql'
        entry.write_bytes(b'changed')
        self.assertIn('runtime-bundle-drift', self.report([], runtime_db=folder)['issues'])
        entry.unlink()
        self.assertIn('runtime-bundle-drift', self.report([], runtime_db=folder)['issues'])
        entry.write_bytes(b'abc')
        (folder / 'migrations/evil.sql').write_bytes(b'DROP DATABASE')
        self.assertIn('runtime-bundle-drift', self.report([], runtime_db=folder)['issues'])

    def test_failed_live_query_suppresses_credentials_and_never_returns_empty_ledger(self):
        class Manager:
            def verify_devhost_mysql(self):
                return 'verified-mysql'

            def run(self, *args, **kwargs):
                raise RuntimeError('password=secret-business-row')
        with self.assertRaises(ValueError) as raised:
            self.api.read_live_ledger(Manager())
        self.assertNotIn('secret-business-row', str(raised.exception))

    def test_baseline_uses_prepared_manifest_not_dump_bytes(self):
        report = self.report([{'database_name': 'hm-item', 'checksum': SHA_ABC}], runtime_db=self.runtime())
        item = next(row for row in report['baselines'] if row['database'] == 'hm-item')
        self.assertEqual(item['state'], 'applied')
        self.assertEqual(report['baselines'][0]['state'], 'pending')

    def test_no_runtime_baseline_does_not_claim_full_verification(self):
        report = self.report([{'database_name': 'hm-item', 'checksum': SHA_ABC}])
        self.assertEqual(report['baselines'][1]['state'], 'unverifiable')
        self.assertIn('baseline-unavailable', report['issues'])

    def test_completed_selection_requires_baselines_and_every_selected_migration(self):
        ledger = self.complete_ddl_ledger()
        folder = self.runtime()
        self.assertEqual(self.report(ledger, runtime_db=folder)['deployment'], 'selected-plan-applied')
        self.assertEqual(self.report(ledger, runtime_db=folder, include_opt_in=True)['deployment'], 'incomplete')

    def test_live_reader_uses_only_metadata_and_ledger_in_read_only_transaction(self):
        class Manager:
            def verify_devhost_mysql(self):
                return 'verified-mysql'

            def run(inner, command, **kwargs):
                self.assertEqual(command[:3], ['docker', 'exec', '-i'])
                self.assertEqual(command[3], 'verified-mysql')
                sql = kwargs['input']
                self.assertIn('START TRANSACTION READ ONLY', sql)
                self.assertNotIn('SELECT *', sql)
                self.assertNotIn('CREATE ', sql)
                self.assertIn('information_schema.tables', sql)
                self.assertIn('database_name,checksum', sql)
                self.assertIn("SET SESSION time_zone='+00:00';", sql)
                self.assertLess(sql.index('SET SESSION time_zone='), sql.index('START TRANSACTION READ ONLY'))
                self.assertIn("DATE_FORMAT(applied_at, '%Y-%m-%dT%H:%i:%sZ')", sql)
                return '1\nhm-item:20261014_01_sku_inventory\t' + SHA_ABC + '\t2026-10-28T01:02:03Z\n'
        self.assertEqual(self.api.read_live_ledger(Manager()), [dict(self.row(), applied_at='2026-10-28T01:02:03Z')])

    def test_live_missing_table_and_query_failure_are_not_empty_ledger(self):
        class Manager:
            def verify_devhost_mysql(self):
                return 'verified-mysql'

            def run(self, *args, **kwargs):
                return '0\n'
        with self.assertRaises(ValueError):
            self.api.read_live_ledger(Manager())

    def test_cli_exit_codes_and_sensitive_exception_redaction(self):
        manifest = self.root / 'db/version-manifest.json'
        manifest.write_text(json.dumps(self.manifest), encoding='utf-8')
        args = ['verify', '--root', str(self.root)]
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(self.api.main(args), 0)
        ledger = self.root / 'ledger.json'
        ledger.write_text('[]', encoding='utf-8')
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(self.api.main(args + ['--ledger-file', str(ledger)]), 1)
        ledger.write_text('password=never-print-this', encoding='utf-8')
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            self.assertEqual(self.api.main(args + ['--ledger-file', str(ledger)]), 2)
        self.assertNotIn('never-print-this', output.getvalue())

    def complete_ddl_ledger(self):
        return ([self.row(index) for index, entry in enumerate(self.manifest['migrations'])
                 if entry['registration'] == 'default']
                + [{'database_name': db, 'checksum': SHA_ABC} for db in self.policy.DATABASES])

    def trusted_source(self):
        path = self.root / 'source-manifest.json'
        # This is the importer's manifest shape, not a fabricated migration hash.
        path.write_text(json.dumps({'format_version': 1, 'sources': [
            {'database': db, 'file': db + '.sql', 'bytes': 3, 'sha256': SHA_ABC, 'tables': []}
            for db in self.policy.DATABASES[:6]]}), encoding='utf-8')
        return path

    def test_recognized_data_cutover_without_source_does_not_block_complete_ddl(self):
        ledger = self.complete_ddl_ledger() + [{'database_name': 'data:legacy-wallet-opening-v1', 'checksum': SHA_ABC}]
        report = self.report(ledger, runtime_db=self.runtime())
        self.assertEqual(report['deployment'], 'selected-plan-applied')
        self.assertEqual(report['unregistered_ledger_count'], 0)
        self.assertEqual(report['data_migrations'][0]['state'], 'recorded-unverified')
        self.assertIsNone(report['data_migrations'][0]['expected_checksum'])

    def test_data_cutover_matches_exact_raw_trusted_source_manifest(self):
        import hashlib
        source = self.trusted_source()
        source.write_bytes(b'\xef\xbb\xbf' + source.read_bytes() + b'\r\n')
        expected = hashlib.sha256(source.read_bytes()).hexdigest()
        report = self.report([{'database_name': 'data:legacy-wallet-opening-v1', 'checksum': expected}],
                             trusted_source_manifest=source)
        self.assertEqual(report['data_migrations'][0]['state'], 'applied')
        self.assertEqual(report['data_migrations'][0]['expected_checksum'], expected)

    def test_data_cutover_checksum_mismatch_is_detected_without_changing_ddl_completeness(self):
        report = self.report(self.complete_ddl_ledger() + [
            {'database_name': 'data:legacy-wallet-opening-v1', 'checksum': '0' * 64}],
            runtime_db=self.runtime(), trusted_source_manifest=self.trusted_source())
        self.assertEqual(report['data_migrations'][0]['state'], 'checksum-drift')
        self.assertIn('data-checksum-drift', report['issues'])
        self.assertTrue(report['ddl_complete'])

    def test_data_marker_absence_is_optional_and_not_ddl_pending(self):
        report = self.report(self.complete_ddl_ledger(), runtime_db=self.runtime())
        self.assertEqual(report['data_migrations'][0]['state'], 'not-recorded')
        self.assertEqual(report['deployment'], 'selected-plan-applied')

    def test_other_data_keys_are_still_unknown_and_not_echoed(self):
        report = self.report([{'database_name': 'data:unknown-sensitive-cutover', 'checksum': SHA_ABC}])
        self.assertEqual(report['unregistered_ledger_count'], 1)
        self.assertIn('unregistered-ledger', report['issues'])
        self.assertNotIn('unknown-sensitive-cutover', json.dumps(report))

    def test_invalid_trusted_source_manifest_is_rejected(self):
        source = self.trusted_source()
        source.write_text('{"format_version":1,"sources":[]}', encoding='utf-8')
        with self.assertRaises(ValueError):
            self.report([], trusted_source_manifest=source)

    def test_cli_trusted_data_expectation_fails_on_mismatch(self):
        (self.root / 'db/version-manifest.json').write_text(json.dumps(self.manifest), encoding='utf-8')
        ledger = self.root / 'ledger.json'
        ledger.write_text(json.dumps(self.complete_ddl_ledger() + [
            {'database_name': 'data:legacy-wallet-opening-v1', 'checksum': '0' * 64}]), encoding='utf-8')
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            code = self.api.main(['verify', '--root', str(self.root), '--ledger-file', str(ledger),
                                  '--runtime-db', str(self.runtime()),
                                  '--trusted-source-manifest', str(self.trusted_source())])
        self.assertEqual(code, 1)
        self.assertIn('data-checksum-drift', json.loads(output.getvalue())['issues'])

    def test_real_manager_live_reader_keeps_runtime_and_configuration_unchanged(self):
        spec = importlib.util.spec_from_file_location('readonly_manager', REFERENCE / 'deploy/scripts/manage.py')
        module = importlib.util.module_from_spec(spec)
        with patch.dict(sys.modules, {'prepare': self.policy}), patch.object(sys, 'path', [str(REFERENCE / 'deploy/scripts')] + sys.path):
            spec.loader.exec_module(module)
        manager = module.Manager('dev-host')
        self.assertEqual(manager.runtime, module.DEPLOY / 'runtime/dev-host')
        manager.runtime = self.root / 'retained-runtime'
        manager.runtime.mkdir()
        (manager.runtime / 'compose.env').write_text("MYSQL_IMAGE='mysql:8.4.4'\n", encoding='utf-8')
        before = {p.relative_to(self.root).as_posix(): p.read_bytes() for p in self.root.rglob('*') if p.is_file()}

        def docker(command, **kwargs):
            if command[:2] == ['docker', 'ps']:
                return 'zmall-mysql-1|mysql:8.4.4|Up 3 hours (healthy)'
            if command[:2] == ['docker', 'inspect']:
                return '[{"Type":"volume","Name":"zmall_mysql-data","Destination":"/var/lib/mysql"}]'
            self.assertEqual(command[:4], ['docker', 'exec', '-i', 'zmall-mysql-1'])
            return '1\nhm-item:20261014_01_sku_inventory\t' + SHA_ABC + '\t2026-10-28T01:02:03Z\n'

        with patch.object(manager, 'run', side_effect=docker), patch.object(manager, 'config', side_effect=AssertionError('config invoked')):
            self.assertEqual(self.api.read_live_ledger(manager), [dict(self.row(), applied_at='2026-10-28T01:02:03Z')])
        after = {p.relative_to(self.root).as_posix(): p.read_bytes() for p in self.root.rglob('*') if p.is_file()}
        self.assertEqual(before, after)

    def test_success_timestamps_are_shown_separately_for_baseline_ddl_and_data_markers(self):
        ledger = [dict(self.row(), applied_at='2026-10-28T01:02:03Z'),
                  {'database_name': 'hm-item', 'checksum': SHA_ABC, 'applied_at': '2026-10-27T23:59:59Z'},
                  {'database_name': 'data:legacy-wallet-opening-v1', 'checksum': SHA_ABC,
                   'applied_at': '2026-10-28T06:07:08Z'}]
        report = self.report(ledger, runtime_db=self.runtime())
        self.assertEqual(report['baselines'][1].get('applied_at'), '2026-10-27T23:59:59Z')
        self.assertEqual(report['migrations'][0].get('applied_at'), '2026-10-28T01:02:03Z')
        self.assertEqual(report['data_migrations'][0].get('applied_at'), '2026-10-28T06:07:08Z')
        self.assertEqual(report.get('data_markers'), report['data_migrations'])
        self.assertEqual(report['execution_order_evidence'], 'not-recorded')

    def test_offline_legacy_rows_and_unobserved_items_do_not_invent_timestamps(self):
        for ledger in (None, [], [self.row()]):
            report = self.report(ledger)
            for row in report['baselines'] + report['migrations'] + report['data_migrations']:
                self.assertIn('applied_at', row)
                self.assertIsNone(row['applied_at'])

    def test_present_timestamp_requires_strict_ascii_utc_and_valid_calendar(self):
        invalid = [None, 123, '', '乱码', '2026-10-28 01:02:03', '2026-10-28T01:02:03+00:00',
                   '2026-10-28T01:02:03.000Z', '2026-10-28T01:02:03Z\n', '2026-02-29T00:00:00Z',
                   '2026-10-28T24:00:00Z', '0000-00-00T00:00:00Z', '２０２６-10-28T01:02:03Z']
        for value in invalid:
            with self.subTest(value=value), self.assertRaises(ValueError):
                self.report([dict(self.row(), applied_at=value)])
        report = self.report([dict(self.row(), applied_at='2024-02-29T23:59:59Z')])
        self.assertEqual(report['migrations'][0].get('applied_at'), '2024-02-29T23:59:59Z')

    def test_unknown_marker_timestamp_and_key_are_not_echoed(self):
        report = self.report([{'database_name': 'data:private-unknown', 'checksum': SHA_ABC,
                               'applied_at': '2040-01-02T03:04:05Z'}])
        self.assertEqual(report['unregistered_ledger_count'], 1)
        self.assertNotIn('private-unknown', json.dumps(report))
        self.assertNotIn('2040-01-02T03:04:05Z', json.dumps(report))

    def test_live_timestamp_garbage_or_missing_column_fails_closed(self):
        class Manager:
            def verify_devhost_mysql(self):
                return 'verified-mysql'

            def run(self, *args, **kwargs):
                return self.output
        manager = Manager()
        for suffix in ('', '\tgarbled-private-value', '\t2026-02-30T00:00:00Z', '\tNULL'):
            manager.output = '1\nhm-item:20261014_01_sku_inventory\t' + SHA_ABC + suffix + '\n'
            with self.subTest(suffix=suffix):
                with self.assertRaises(ValueError) as raised:
                    self.api.read_live_ledger(manager)
                self.assertNotIn('garbled-private-value', str(raised.exception))

    def test_cli_rejects_invalid_timestamp_without_echoing_ledger_value(self):
        (self.root / 'db/version-manifest.json').write_text(json.dumps(self.manifest), encoding='utf-8')
        ledger = self.root / 'ledger.json'
        ledger.write_text(json.dumps([dict(self.row(), applied_at='garbled-private-value')]), encoding='utf-8')
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            code = self.api.main(['status', '--root', str(self.root), '--ledger-file', str(ledger)])
        self.assertEqual(code, 2)
        self.assertNotIn('garbled-private-value', output.getvalue())


if __name__ == '__main__':
    unittest.main()
