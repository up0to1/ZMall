"""Offline Linux volume backup/restore. Run only with quiescent volume mounts.

No Docker lifecycle operations here: callers must ensure all writers are stopped.
Archives contain private data and must stay in the ignored deploy/backups directory.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import stat
import subprocess
import tarfile


def digest(stream):
    result = hashlib.sha256()
    for block in iter(lambda: stream.read(4 * 1024 * 1024), b''):
        result.update(block)
    return result.hexdigest()


def tree(root):
    result = {}

    def visit(path, key):
        info = path.lstat()
        entry = {'mode': stat.S_IMODE(info.st_mode), 'uid': info.st_uid,
                 'gid': info.st_gid, 'mtime': int(info.st_mtime)}
        if stat.S_ISLNK(info.st_mode):
            entry.update(kind='symlink', link=os.readlink(path))
        elif stat.S_ISDIR(info.st_mode):
            entry['kind'] = 'dir'
        elif stat.S_ISREG(info.st_mode):
            with path.open('rb') as stream:
                entry.update(kind='file', size=info.st_size, sha256=digest(stream))
        else:
            raise ValueError('Unsupported special file in offline volume')
        result[key] = entry
        if entry['kind'] == 'dir':
            for child in sorted(path.iterdir()):
                visit(child, child.relative_to(root).as_posix())

    visit(root, '.')
    return result


def paths(directory, name):
    if not re.fullmatch(r'[a-z0-9][a-z0-9_-]{0,127}', name):
        raise ValueError('Invalid archive name')
    return directory / (name + '.tar'), directory / (name + '.json')


def verify_archive(archive, entries):
    seen = {}
    with tarfile.open(archive, 'r:') as source:
        for member in source:
            path = PurePosixPath(member.name)
            if path.is_absolute() or '..' in path.parts:
                raise ValueError('Unsafe archive member')
            name = path.as_posix()
            if name in seen:
                raise ValueError('Duplicate archive member')
            entry = {'mode': member.mode, 'uid': member.uid, 'gid': member.gid,
                     'mtime': int(member.mtime)}
            if member.isdir():
                entry['kind'] = 'dir'
            elif member.issym():
                entry.update(kind='symlink', link=member.linkname)
            elif member.isfile() or member.islnk():
                if member.islnk() and (PurePosixPath(member.linkname).is_absolute()
                                      or '..' in PurePosixPath(member.linkname).parts):
                    raise ValueError('Unsafe archive hard link')
                with source.extractfile(member) as stream:
                    entry.update(kind='file', size=entries.get(name, {}).get('size'),
                                 sha256=digest(stream))
            else:
                raise ValueError('Unsupported archive entry')
            seen[name] = entry
    if seen != entries:
        raise ValueError('Archive does not match original volume manifest')


def backup(source, directory, name):
    archive, manifest_path = paths(directory, name)
    if archive.exists() or manifest_path.exists():
        raise ValueError('Backup already exists; refusing overwrite')
    entries = tree(source)
    # Do not use SEEK_HOLE sparse optimization: Windows/WSL bind mounts can
    # report holes inconsistently. Content verification caught truncated data.
    subprocess.run(['tar', '--numeric-owner', '-cpf', str(archive),
                    '-C', str(source), '.'], check=True, capture_output=True)
    if tree(source) != entries:
        raise ValueError('Source changed during backup; stop all writers')
    verify_archive(archive, entries)
    with archive.open('rb') as stream:
        checksum = digest(stream)
    manifest_path.write_text(json.dumps({'format': 1, 'sha256': checksum,
                                        'tree': entries}, sort_keys=True), encoding='utf-8')
    archive.chmod(0o600)
    manifest_path.chmod(0o600)
    return {'entries': len(entries), 'archive_bytes': archive.stat().st_size,
            'archive_sha256': checksum, 'verified': True}


def restore(target, directory, name):
    if any(target.iterdir()):
        raise ValueError('Target must be empty; refusing overwrite')
    archive, manifest_path = paths(directory, name)
    manifest = json.loads(manifest_path.read_text(encoding='utf-8'))
    with archive.open('rb') as stream:
        if digest(stream) != manifest['sha256']:
            raise ValueError('Archive checksum mismatch')
    verify_archive(archive, manifest['tree'])
    subprocess.run(['tar', '--numeric-owner', '--same-owner', '--same-permissions',
                    '-xpf', str(archive), '-C', str(target)],
                   check=True, capture_output=True)
    if tree(target) != manifest['tree']:
        raise ValueError('Restored volume failed content/ownership/mode verification')
    return {'entries': len(manifest['tree']), 'verified': True}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('backup', 'restore'))
    parser.add_argument('name')
    args = parser.parse_args()
    if args.action == 'backup':
        result = backup(Path('/source'), Path('/backup'), args.name)
    else:
        result = restore(Path('/target'), Path('/backup'), args.name)
    print(json.dumps(result))


if __name__ == '__main__':
    main()
