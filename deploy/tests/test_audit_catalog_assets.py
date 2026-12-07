import tempfile
import hashlib
import io
import tarfile
import unittest
from pathlib import Path

from deploy.scripts.audit_catalog_assets import inspect_archive, reconcile


class CatalogAuditTest(unittest.TestCase):
    def archive(self, path, files):
        with tarfile.open(path, 'w') as archive:
            for name, payload in files:
                entry = tarfile.TarInfo(name)
                entry.size = len(payload)
                archive.addfile(entry, io.BytesIO(payload))
        return hashlib.sha256(path.read_bytes()).hexdigest()

    def test_restore_recovers_original_only_and_preserves_existing_files(self):
        from PIL import Image
        image = io.BytesIO()
        Image.new('RGB', (2, 2)).save(image, format='PNG')
        with tempfile.TemporaryDirectory() as root:
            root = Path(root)
            uploads = root / 'uploads'
            uploads.mkdir()
            archive = root / 'images.tar'
            digest = self.archive(archive, [('items/a.png', image.getvalue()), ('items/b.png', image.getvalue())])
            report = {'missing_local_images': {'items/a.png': [], 'items/b.png': []}}
            (uploads / 'items').mkdir()
            (uploads / 'items/b.png').write_bytes(b'newer image')
            inspect_archive(report, uploads, archive, digest, True)
            self.assertEqual(report['restored_original_images'], ['items/a.png'])
            self.assertEqual((uploads / 'items/a.png').read_bytes(), image.getvalue())
            self.assertEqual((uploads / 'items/b.png').read_bytes(), b'newer image')
            inspect_archive(report, uploads, archive, digest, True)
            self.assertEqual(report['restored_original_images'], [])

    def test_restore_rejects_hash_mismatch_before_writing(self):
        with tempfile.TemporaryDirectory() as root:
            root = Path(root)
            archive = root / 'images.tar'
            self.archive(archive, [('image.png', b'bad image')])
            with self.assertRaisesRegex(ValueError, 'SHA-256'):
                inspect_archive({'missing_local_images': {'image.png': []}}, root, archive, '0' * 64, True)
            self.assertFalse((root / 'image.png').exists())

    def test_restore_rejects_duplicate_paths_traversal_and_invalid_images(self):
        with tempfile.TemporaryDirectory() as root:
            root = Path(root)
            uploads = root / 'uploads'
            uploads.mkdir()
            archive = root / 'images.tar'
            digest = self.archive(archive, [('a.png', b'1'), ('a.png', b'2'), ('../outside.png', b'3'), ('bad.png', b'4')])
            report = {'missing_local_images': {'a.png': [], '../outside.png': [], 'bad.png': []}}
            inspect_archive(report, uploads, archive, digest, True)
            self.assertEqual(report['restored_original_images'], [])
            self.assertEqual(len(report['skipped_image_restores']), 3)
            self.assertFalse((root / 'outside.png').exists())

    def test_distinguishes_missing_images_orphans_and_disabled_stock(self):
        with tempfile.TemporaryDirectory() as root:
            uploads = Path(root)
            (uploads / 'ok.jpg').write_bytes(b'image')
            rows = [
                ['item', 1, 1, 8, 1, '/uploads/ok.jpg', ['/uploads/missing.jpg'], None],
                ['item', 2, 2, 3, 1, None, None, None],
                ['sku', 4, 1, 8, 1, '/uploads/missing.jpg'],
                ['sku', 5, 0, 3, 2, None],
                ['sku', 6, 1, 4, 999, '/uploads/../outside.jpg'],
            ]
            report = reconcile(rows, uploads)
            self.assertEqual(report['orphan_skus'], {999: [6]})
            self.assertEqual([x['item'] for x in report['inventory_issues']], [2])
            self.assertEqual(report['empty_item_image_refs'], [['item', 2, 'image']])
            self.assertEqual(report['missing_local_images'], {
                'missing.jpg': [['item', 1, 'main_images'], ['sku', 4, 'image']],
            })
            self.assertIn('/uploads/../outside.jpg', report['unverified_images'])
