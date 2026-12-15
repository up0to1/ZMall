import importlib.util
import json
import shutil
from unittest.mock import patch
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parents[1] / 'scripts' / 'prepare.py'
ROOT = Path(__file__).resolve().parents[2]


class PrepareTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        if not SCRIPT.exists():
            return
        spec = importlib.util.spec_from_file_location('prepare', SCRIPT)
        cls.module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(cls.module)

    def api(self):
        self.assertTrue(SCRIPT.exists(), 'deployment schema preparer is missing')
        return self.module

    def test_pay_schema_cannot_recreate_or_write_item_database(self):
        sql = '''DROP DATABASE IF EXISTS `hm-item`;
        CREATE DATABASE `hm-item`; USE `hm-item`;
        CREATE TABLE `pay_order` (`id` bigint(0), `note` varchar(80) COMMENT 'a;b');
        INSERT INTO `pay_order` VALUES (1, 'private');'''
        result = self.api().extract_schema(sql, 'hm-pay')
        self.assertIn('USE `hm-pay`;', result)
        self.assertIn('CREATE TABLE IF NOT EXISTS `pay_order`', result)
        self.assertIn("COMMENT 'a;b'", result)
        self.assertNotIn('hm-item', result)
        self.assertNotIn('DROP', result)
        self.assertNotIn('private', result)
        self.assertNotIn('bigint(0)', result)

    def test_quoted_create_table_in_insert_is_not_executed(self):
        result = self.api().extract_schema(
            "CREATE TABLE `t` (`id` int); INSERT INTO `t` VALUES ('CREATE TABLE `evil` (`id` int);');", 'hm-user')
        self.assertNotIn('evil', result)
        self.assertNotIn('INSERT', result)

    def test_clean_clone_gateway_routes_survive_repeated_prepare(self):
        import yaml
        module = self.api()
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            deploy = root / 'deploy'
            shutil.copytree(ROOT / 'deploy/demo/apps', deploy / 'demo/apps')
            with patch.object(module, 'ROOT', root), patch.object(module, 'DEPLOY', deploy):
                for _ in range(2):
                    module.build_resources()
                    config = yaml.safe_load((deploy / 'build-resources/hm-gateway/src/main/resources/application.yaml')
                                            .read_text(encoding='utf8'))
                    routes = config['spring']['cloud']['gateway']['routes']
                    self.assertEqual(len(routes), len({row['id'] for row in routes}))
                    ws = [row for row in routes if row['uri'].startswith('lb:ws://')]
                    self.assertEqual({row['id'] for row in ws}, {'ai-outfit-ws', 'ai-models-ws'})
                    item = next(row for row in routes if row['id'] == 'item')
                    self.assertIn('/skus/by-spu/**', item['predicates'][0])
                    self.assertIn('/skus/by-spu/**', config['hm']['auth']['excludePaths'])

    def test_unknown_database_rejected(self):
        with self.assertRaises(ValueError):
            self.api().extract_schema('CREATE TABLE `t` (`id` int);', 'mysql')

    def test_host_ports_are_mode_scoped_and_validated(self):
        ports = self.api().connection_ports('dev-host', {'DEV_MYSQL_PORT': '13306', 'DEV_REDIS_PORT': '16379'})
        self.assertEqual(ports, {'MYSQL_PORT': '13306', 'REDIS_PORT': '16379'})
        self.assertEqual(self.api().connection_ports('container', {'DEV_MYSQL_PORT': '13306'}),
                         {'MYSQL_PORT': '3306', 'REDIS_PORT': '6379'})
        with self.assertRaises(ValueError):
            self.api().connection_ports('dev-host', {'DEV_REDIS_PORT': '65536'})

    def test_empty_dump_rejected(self):
        with self.assertRaises(ValueError):
            self.api().extract_schema('INSERT INTO t VALUES (1);', 'hm-user')

    def test_env_values_do_not_execute_or_interpolate(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / 'private.env'
            path.write_text("PASSWORD='a$HOME`whoami`#x'\n", encoding='utf-8')
            self.assertEqual(self.api().read_env(path)['PASSWORD'], 'a$HOME`whoami`#x')

    def test_new_private_env_creates_a_distinct_source_authority_credential(self):
        module = self.api()
        with tempfile.TemporaryDirectory() as folder:
            deploy = Path(folder)
            (deploy / 'env').mkdir()
            (deploy / 'env' / 'local.env.example').write_text(
                'SOURCE_AUTH_ITEM_SECRET=GENERATE\n', encoding='utf-8')
            (deploy / 'images.lock.json').write_text(json.dumps({'images': {}}), encoding='utf-8')
            output = deploy / 'runtime' / 'local.env'
            previous = module.DEPLOY
            try:
                module.DEPLOY = deploy
                module.new_private_env(output)
                generated = module.read_env(output)['SOURCE_AUTH_ITEM_SECRET']
            finally:
                module.DEPLOY = previous

        self.assertNotEqual(generated, 'GENERATE')
        self.assertGreaterEqual(len(generated), 64)

    def test_source_authority_secret_is_scoped_to_item_and_user_service_configs(self):
        module = self.api()
        shared = {'server.port': 8080, 'hm.application.name': 'base'}
        env = {'SOURCE_AUTH_ITEM_SECRET': 'private-hmac-secret'}

        item = module.java_config_for_service(shared, 'item-service', env)
        user = module.java_config_for_service(shared, 'user-service', env)
        gateway = module.java_config_for_service(shared, 'gateway', env)

        self.assertEqual(item['hm.source-authority.item-client.shared-secret'], 'private-hmac-secret')
        self.assertEqual(user['hm.source-authority.client-secrets.item-service'], 'private-hmac-secret')
        self.assertNotIn('source-authority', gateway)
        self.assertNotIn('source-authority', shared)
        self.assertEqual(shared, {'server.port': 8080, 'hm.application.name': 'base'})

    def test_source_authority_secret_requires_32_bytes_of_hex(self):
        validate = self.api().validate_source_authority_secret
        validate({'SOURCE_AUTH_ITEM_SECRET': 'aB' * 32})
        for secret in ('', 'GENERATE', 'a' * 40, 'g' * 64):
            with self.subTest(secret_length=len(secret)):
                with self.assertRaises(ValueError):
                    validate({'SOURCE_AUTH_ITEM_SECRET': secret})

    def test_delegated_auth_secret_has_a_separate_fixed_user_service_client_allowlist(self):
        module = self.api()
        env = {'SOURCE_AUTH_ITEM_SECRET': 'a' * 64, 'SOURCE_AUTH_MALLWORK_SECRET': 'b' * 64}
        user = module.java_config_for_service({}, 'user-service', env)
        self.assertEqual(user['hm.source-authority.client-secrets.mallwork'], 'b' * 64)
        self.assertEqual(user['hm.source-authority.mallwork-client-ids'], ['mallwork'])
        for service in ('item-service', 'gateway', 'cart-service'):
            self.assertNotIn('hm.source-authority.client-secrets.mallwork', module.java_config_for_service({}, service, env))
        self.assertNotIn('hm.source-authority.mallwork-client-ids', module.java_config_for_service({}, 'user-service', {}))
        with self.assertRaises(ValueError):
            module.java_config_for_service({}, 'user-service', {'SOURCE_AUTH_MALLWORK_SECRET': 'short'})

    def test_unresolved_template_fails_closed(self):
        with self.assertRaises(ValueError):
            self.api().render('password: @@MISSING@@', {})

    def test_explicit_db_name_qualification_rejected(self):
        with self.assertRaises(ValueError):
            self.api().extract_schema('CREATE TABLE `hm-item`.`pay_order` (`id` int);', 'hm-pay')

    def test_sql_statement_parser_honors_custom_delimiter_for_trigger_bodies(self):
        sql = """CREATE TABLE sample (id INT);
DELIMITER $$
CREATE TRIGGER sample_before_insert BEFORE INSERT ON sample
FOR EACH ROW
BEGIN
  IF NEW.id < 0 THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'bad; id';
  END IF;
END$$
DELIMITER ;
INSERT INTO sample VALUES (1);
"""

        parsed = list(self.api().statements(sql))

        self.assertEqual(len(parsed), 3)
        self.assertEqual(parsed[0], 'CREATE TABLE sample (id INT)')
        self.assertIn("MESSAGE_TEXT = 'bad; id';", parsed[1])
        self.assertIn('END IF;\nEND', parsed[1])
        self.assertEqual(parsed[2], 'INSERT INTO sample VALUES (1)')

    def test_deployment_migrations_are_explicitly_routed_and_exclude_unsafe_history(self):
        sources = tuple(self.api().approved_migration_sources(ROOT))

        self.assertEqual(
            [(database, filename) for database, filename, _ in sources],
            [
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
            ],
        )
        self.assertEqual([int(path.name.split('_', 1)[0]) for _, _, path in sources],
                         list(range(1, len(sources) + 1)))
        self.assertTrue(all(path.parent == ROOT / 'db' / 'migrations' for _, _, path in sources))

    def test_seata_tc_journal_is_shipped_only_after_explicit_opt_in(self):
        default_migrations = self.api().approved_migrations(ROOT)
        opted_in_migrations = self.api().approved_migrations(ROOT, include_seata_journal=True)

        seata_journal = ('seata', ROOT / 'db' / 'migrations' / 'optional/001_seata_decision_journal.sql')
        self.assertNotIn(seata_journal, default_migrations)
        self.assertEqual(opted_in_migrations[-1], seata_journal)
        self.assertEqual(len(opted_in_migrations), len(default_migrations) + 1)

    def test_seata_journal_opt_in_flag_fails_closed(self):
        enabled = self.api().seata_journal_enabled
        self.assertFalse(enabled({}))
        self.assertFalse(enabled({'ZMALL_ENABLE_SEATA_DECISION_JOURNAL': '0'}))
        self.assertTrue(enabled({'ZMALL_ENABLE_SEATA_DECISION_JOURNAL': '1'}))
        with self.assertRaises(ValueError):
            enabled({'ZMALL_ENABLE_SEATA_DECISION_JOURNAL': 'true'})

    def test_v21_source_authority_migration_uses_owner_model_and_auditable_balance_ledger(self):
        migration = ROOT / 'db' / 'migrations' / '012_source_authority_v21.sql'
        sql = migration.read_text(encoding='utf-8-sig').lower()

        for table in (
            'source_auth_decision_audit', 'source_auth_nonce', 'source_authority_change_audit',
            'source_platform_bootstrap_state', 'source_platform_capability_grant',
            'source_platform_operator', 'source_store_delegation', 'user_balance_ledger',
        ):
            self.assertIn('create table if not exists `' + table + '`', sql)
        self.assertNotIn('source_store_manager_assignment', sql)
        self.assertNotIn('source_store_capability_grant', sql)
        self.assertIn('authorized_store_ids` json null', sql)
        self.assertIn('allowed_store_ids` json not null', sql)
        self.assertIn("json_type(`allowed_store_ids`)='array'", sql)
        self.assertIn('authority_version bigint not null default 1 check (authority_version > 0)', sql)
        self.assertIn('unique key `uk_balance_business_key` (`business_key`)', sql)
        self.assertIn('unique key `uk_balance_one_debit` (`debit_payment_slot`)', sql)
        self.assertNotRegex(sql, r'(?im)^\s*(insert|update|delete|drop|truncate|replace)\b')

    def test_v21_existing_table_migrations_cover_documented_columns_and_constraints(self):
        migrations = {
            'inventory': ROOT / 'db' / 'migrations' / '013_v21_inventory_context.sql',
            'outbox': ROOT / 'db' / 'migrations' / '014_outbox_delivery_backfill.sql',
            'balance': ROOT / 'db' / 'migrations' / '015_v21_balance_constraints.sql',
            'payment': ROOT / 'db' / 'migrations' / '016_v21_pay_reconciliation.sql',
            'wallet_credit_purchase': ROOT / 'db' / 'migrations' / '017_wallet_credit_purchase.sql',
            'pay_confirmed_ledger': ROOT / 'db' / 'migrations' / '018_pay_confirmed_ledger_check.sql',
        }
        sql = {name: path.read_text(encoding='utf-8-sig').lower() for name, path in migrations.items()}

        for column in ('actor_user_id', 'request_origin', 'origin_client_id', 'confirmation_id',
                       'confirmation_hash', 'reason_code', 'reason_text'):
            self.assertIn(column, sql['inventory'])
        for constraint in ('ck_inventory_origin', 'ck_inventory_agent_confirmation',
                           'ck_inventory_manual_reason', 'uk_inventory_confirmation', 'idx_inventory_actor_time'):
            self.assertIn(constraint, sql['inventory'])
        self.assertIn('connector_outbox_delivery', sql['outbox'])
        self.assertIn('insert into', sql['outbox'])
        self.assertFalse(any(filename == '20261027_03_outbox_delivery_cleanup.sql'
                             for _, filename, _ in self.api().approved_migration_sources(ROOT)))
        for field in ('ledger_entry_id', 'balance_evidence', 'reconcile_after', 'reconcile_attempts', 'order_notified_at'):
            self.assertIn(field, sql['payment'])
        for check in ('uk_pay_business_order', 'ck_pay_status_range', 'ck_pay_reconcile_attempts', 'idx_pay_reconcile'):
            self.assertIn(check, sql['payment'])
        self.assertIn('modify column balance int not null default 0', sql['balance'])
        self.assertIn('ck_user_balance_nonnegative', sql['balance'])
        self.assertIn("operation_type='credit_purchase'", sql['wallet_credit_purchase'])
        self.assertIn('drop check ck_balance_operation', sql['wallet_credit_purchase'])
        self.assertIn('ck_pay_confirmed_ledger', sql['pay_confirmed_ledger'])

    def test_anonymous_user_anchor_migration_is_reviewed_and_non_loginable(self):
        filename = '021_anonymous_user_anchor.sql'
        migration = ROOT / 'db' / 'migrations' / filename
        sql = migration.read_text(encoding='utf-8-sig').lower()

        self.assertIn(('hm-user', migration), self.api().approved_migrations(ROOT))
        self.assertIn('no_auto_value_on_zero', sql)
        self.assertIn("select 0, '__account_erasure__'", sql)
        self.assertIn("utc_timestamp(), utc_timestamp(), 0, 0, 1", sql)
        self.assertIn('where not exists (select 1 from `user` where `id` = 0)', sql)
        self.assertIn('drop index `uk_balance_one_opening`', sql)
        self.assertIn("case when `operation_type`='opening' and `user_id`>0 then `user_id` else null end", sql)


if __name__ == '__main__':
    unittest.main()
