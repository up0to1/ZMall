"""Offline checks for the public database boundary and bootstrap guards."""
import sys
import unittest
from pathlib import Path
from unittest.mock import MagicMock

DEPLOY = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(DEPLOY / 'scripts'))
import init_demo
import prepare

BASELINE = DEPLOY / 'demo/baseline'
ENV = {'ZMALL_DEMO': '1', 'DEPLOY_MODE': 'demo'}


class DemoTests(unittest.TestCase):
    def test_schema_files_only_contain_tables_and_triggers(self):
        self.assertEqual({p.stem for p in BASELINE.glob('*.sql')}, set(prepare.DATABASES))
        triggers = []
        for name in prepare.DATABASES:
            statements = list(prepare.statements((BASELINE / (name + '.sql')).read_text(encoding='utf8')))
            self.assertTrue(statements)
            for sql in statements:
                self.assertRegex(sql, r'^CREATE (TABLE|TRIGGER) ')
                if sql.startswith('CREATE TRIGGER'):
                    triggers.append(sql)
        self.assertEqual(len(triggers), 8)

    def test_rejects_non_demo_before_opening_cursor(self):
        connection = MagicMock()
        for env in ({}, dict(ENV, DEPLOY_MODE='dev-host'), dict(ENV, ZMALL_DEMO='0')):
            with self.assertRaises(ValueError):
                init_demo.initialize(connection, BASELINE, env)
        connection.cursor.assert_not_called()

    def test_never_adopts_foreign_or_outdated_database(self):
        for databases in (['hm-user'], prepare.DATABASES, [*prepare.DATABASES, 'other']):
            conn = MagicMock()
            cursor = conn.cursor.return_value.__enter__.return_value
            cursor.fetchone.side_effect = [(1,), ('other-checksum',)]
            cursor.fetchall.return_value = [(name,) for name in databases]
            with self.assertRaises(RuntimeError):
                init_demo.initialize(conn, BASELINE, ENV)
            for call in cursor.execute.call_args_list:
                self.assertTrue(call.args[0].startswith('SELECT '))
            conn.begin.assert_not_called()
