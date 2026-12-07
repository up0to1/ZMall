"""Audit catalog references and optionally restore verified originals from a trusted backup."""
import argparse
from collections import Counter, defaultdict
import hashlib
import io
import json
import os
from pathlib import Path
import subprocess
import tarfile
import tempfile
from urllib.parse import urlsplit


SQL = """
SET SESSION TRANSACTION READ ONLY;
START TRANSACTION WITH CONSISTENT SNAPSHOT;
SELECT JSON_ARRAY('item',id,status,stock,item_type,image,main_images,detail_images) FROM item ORDER BY id;
SELECT JSON_ARRAY('sku',id,status,stock,spu_id,image) FROM sku ORDER BY id;
ROLLBACK;
"""


def reconcile(rows, uploads):
    items, variants = {}, defaultdict(list)
    missing, unverified, blank = defaultdict(list), defaultdict(list), []
    uploads = uploads.resolve(strict=True)

    def check(ref, owner):
        if not isinstance(ref, str) or not ref.strip():
            blank.append(owner)
            return
        url = urlsplit(ref)
        if url.scheme or url.netloc or not url.path.startswith('/uploads/'):
            unverified[ref].append(owner)
            return
        key = url.path[len('/uploads/'):]
        path = (uploads / key).resolve()
        if not path.is_relative_to(uploads) or not key or '\\' in key or '..' in key.split('/'):
            unverified[ref].append(owner)
        elif not path.is_file() or path.stat().st_size == 0:
            missing[key].append(owner)

    for kind, ident, status, stock, link, image, *galleries in rows:
        if kind == 'item':
            items[ident] = (status, stock, link)
            check(image, ['item', ident, 'image'])
            for field, images in zip(('main_images', 'detail_images'), galleries):
                if isinstance(images, list):
                    for ref in images:
                        check(ref, ['item', ident, field])
                elif images is not None:
                    unverified[f'invalid {field}'].append(['item', ident, field])
        else:
            variants[link].append((ident, status, stock))
            if image:
                check(image, ['sku', ident, 'image'])
    issues = []
    for ident, (status, stock, kind) in items.items():
        if kind == 1 and status in (1, 2):
            enabled = [amount for _, state, amount in variants.get(ident, []) if state == 1]
            if not enabled or stock != sum(enabled):
                issues.append(dict(item=ident, status=status, item_stock=stock,
                                   enabled_skus=len(enabled), enabled_stock=sum(enabled)))
    return dict(items=len(items), skus=sum(map(len, variants.values())),
                orphan_skus={key: [sku[0] for sku in values] for key, values in variants.items() if key not in items},
                inventory_issues=issues, missing_local_images=dict(missing),
                unverified_images=dict(unverified), empty_item_image_refs=blank)


def inspect_archive(report, uploads, source, expected_sha256, restore=False):
    """Recover only uniquely named, verified original images from a trusted archive."""
    with source.open('rb') as handle:
        digest = hashlib.file_digest(handle, 'sha256').hexdigest()
    if digest != expected_sha256.lower():
        raise ValueError('Upload backup SHA-256 mismatch')
    uploads = uploads.resolve(strict=True)
    restored, skipped = [], {}
    with tarfile.open(source, 'r:*') as archive:
        candidates = defaultdict(list)
        for entry in archive:
            key = entry.name.removeprefix('./')
            if entry.isfile() and entry.size and key in report['missing_local_images']:
                candidates[key].append(entry)
        report.update(archive_sha256=digest, archive_exact_path_matches=sorted(candidates))
        if restore:
            from PIL import Image
            for key, entries in candidates.items():
                target = (uploads / key).resolve()
                if not target.is_relative_to(uploads) or '\\' in key or '..' in key.split('/'):
                    skipped[key] = 'unsafe path'
                    continue
                if len(entries) != 1 or entries[0].size > 25 * 1024 * 1024:
                    skipped[key] = 'ambiguous archive path or image exceeds 25 MiB'
                    continue
                with archive.extractfile(entries[0]) as handle:
                    payload = handle.read(25 * 1024 * 1024 + 1)
                try:
                    with Image.open(io.BytesIO(payload)) as picture:
                        if picture.format not in ('JPEG', 'PNG', 'WEBP', 'GIF'):
                            raise ValueError('unsupported image format')
                        picture.verify()
                except (OSError, ValueError):
                    skipped[key] = 'invalid or unsupported image'
                    continue
                target.parent.mkdir(parents=True, exist_ok=True)
                temporary = None
                try:
                    with tempfile.NamedTemporaryFile(dir=target.parent, delete=False) as destination:
                        temporary = Path(destination.name)
                        destination.write(payload)
                        destination.flush()
                        os.fsync(destination.fileno())
                    # Publish the complete file only if the destination is still absent.
                    os.link(temporary, target)
                except FileExistsError:
                    skipped[key] = 'destination already exists'
                    continue
                finally:
                    if temporary is not None:
                        temporary.unlink(missing_ok=True)
                restored.append(key)
    report.update(restored_original_images=sorted(restored), skipped_image_restores=skipped)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--container', required=True)
    parser.add_argument('--uploads', type=Path, required=True)
    parser.add_argument('--archive', type=Path)
    parser.add_argument('--archive-sha256')
    parser.add_argument('--restore-images', action='store_true',
                        help='Restore only verified original missing images from the hash-checked archive; requires Pillow.')
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    if bool(args.archive) != bool(args.archive_sha256):
        parser.error('Supply both --archive and its manifest --archive-sha256')
    if args.restore_images and not args.archive:
        parser.error('--restore-images requires a hash-checked --archive')
    command = ['docker', 'exec', '-i', args.container, 'sh', '-c',
               'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql --default-character-set=utf8mb4 --batch --raw --skip-column-names -uroot hm-item']
    result = subprocess.run(command, input=SQL.encode(), stdout=subprocess.PIPE, check=True)
    report = reconcile((json.loads(line) for line in result.stdout.splitlines()), args.uploads)
    if args.archive:
        inspect_archive(report, args.uploads, args.archive, args.archive_sha256, args.restore_images)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding='utf-8')
    print(json.dumps(dict(items=report['items'], skus=report['skus'],
                          orphan_skus=sum(map(len, report['orphan_skus'].values())),
                          inventory_issues=report['inventory_issues'],
                          missing_paths=len(report['missing_local_images']),
                          missing_refs=dict(Counter((owner[0] + '.' + owner[2]) for refs in
                                            report['missing_local_images'].values() for owner in refs)),
                          unverified_paths=len(report['unverified_images']),
                          blank_refs=len(report['empty_item_image_refs']),
                          archive_hits=len(report.get('archive_exact_path_matches', [])) if args.archive else None,
                          restored_images=len(report.get('restored_original_images', [])),
                          skipped_restores=len(report.get('skipped_image_restores', {})))))


if __name__ == '__main__':
    main()
