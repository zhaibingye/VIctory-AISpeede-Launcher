"""Assemble the two Windows source assets from reviewed local files, offline.

Python 3.11+. No recursive globs, network, compiler, git, upload or CI-log input.
Stage the dependency component directories under build/public-release-sources/
(originally from the companion dependency ZIP); dependency-members.tsv pins them.
Run after finalizing sources/notices. --check compares the finished assets with
current inputs. To refresh intentionally use --replace. Never selects dist/.
"""
import argparse
import csv
import hashlib
import os
from pathlib import Path, PurePosixPath
import re
import stat
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
OUT = ROOT / 'build/public-release-sources'
CHUNK = 1024 * 1024


def plain(path):
    for part in (path, *path.parents):
        if part.exists() and (part.is_symlink() or getattr(part.lstat(), 'st_file_attributes', 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT):
            raise ValueError(f'reparse point: {part}')
    return path


def listed(name):
    if not re.fullmatch(r'[a-zA-Z0-9_.-]+(?:/[a-zA-Z0-9_.-]+)*', name) or any(p in ('.', '..') for p in name.split('/')):
        raise ValueError(f'not a source member name: {name!r}')
    return name


def digest(source, dest=None):
    h = hashlib.sha256(); size = 0
    while block := source.read(CHUNK):
        h.update(block); size += len(block)
        if dest is not None:
            dest.write(block)
    return h.hexdigest(), size


def file_hash(path):
    with plain(path).open('rb') as source:
        return digest(source)


def require_reviewed(directory, names):
    # Enumerate names only to catch missing CCS; never add an unlisted member.
    for p in plain(directory).iterdir():
        plain(p)
        if p.is_dir():
            require_reviewed(p, names)
        elif p.relative_to(ROOT).as_posix() not in names:
            raise ValueError(f'unreviewed file in build/notice inputs: {p}')


def inventory():
    launcher, deps = {}, {}
    names = (HERE / 'launcher-members.txt').read_text(encoding='utf-8').splitlines()
    reviewed = set(names)
    for directory in ('src', 'native', 'gradle/wrapper', 'scripts/public', 'third-party-notices'):
        require_reviewed(ROOT / directory, reviewed)
    for name in names:
        name = listed(name)
        if name in launcher or PurePosixPath(name).parts[0] in {'.git', '.build-tools', '.gradle', 'build', 'dist'}:
            raise ValueError(f'bad launcher member: {name}')
        path = plain(ROOT / name)
        launcher[name] = (path, *file_hash(path))
        if name.startswith('third-party-notices/'):
            deps[name] = launcher[name]
    launcher['README.md'] = launcher['scripts/ee-ci/LAUNCHER-SOURCE.md']
    archive = plain(ROOT / '.build-tools/7zip/7z2606-src.7z')
    deps['7zip/7z2606-src.7z'] = (archive, 'e0364d39e8208557d939472c9a12d02ed1c12f45ca402e3b408bcaa63b36dd93', 1554409)
    for name in ('MSVC-NOTICE.txt', 'MSVC-V14-LICENSE.txt', 'msvc-redist.sha256'):
        deps['third-party-notices/' + name] = launcher['scripts/public/' + name]
    with (HERE / 'dependency-members.tsv').open(encoding='utf-8', newline='') as src:
        for row in csv.DictReader(src, delimiter='\t'):
            name = listed(row['path']); path = plain(OUT / name)
            if name in deps or name == 'MEMBERS.tsv':
                raise ValueError(f'duplicate dependency member: {name}')
            deps[name] = (path, row['sha256'], int(row['bytes']))
    return launcher, deps


def member_table(items):
    return ('path\tbytes\tsha256\n' + ''.join(f'{n}\t{s}\t{h}\n' for n, (_, h, s) in sorted(items.items()))).encode('utf-8')


def info(name):
    entry = zipfile.ZipInfo(name, (1980, 1, 1, 0, 0, 0))
    entry.create_system = 3
    entry.external_attr = ((0o100755 if name == 'gradlew' else 0o100644) << 16)
    entry.compress_type = zipfile.ZIP_STORED if name.endswith(('.jar', '.xz', '.gz', '.zip', '.png', '.jpg')) else zipfile.ZIP_DEFLATED
    return entry


def build(path, items):
    with zipfile.ZipFile(path, 'x') as archive:
        for name, (src, want_hash, want_size) in sorted(items.items()):
            with plain(src).open('rb') as source, archive.open(info(name), 'w') as dest:
                if digest(source, dest) != (want_hash, want_size):
                    raise ValueError(f'input changed or wrong: {src}')
        archive.writestr(info('MEMBERS.tsv'), member_table(items))


def verify(path, items):
    with zipfile.ZipFile(plain(path)) as archive:
        if sorted(archive.namelist()) != sorted([*items, 'MEMBERS.tsv']) or archive.read('MEMBERS.tsv') != member_table(items):
            raise ValueError(f'member table changed: {path.name}')
        for name, (_, want_hash, want_size) in items.items():
            with archive.open(name) as src:
                if digest(src) != (want_hash, want_size):
                    raise ValueError(f'wrong archived bytes: {name}')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    options = parser.add_mutually_exclusive_group()
    options.add_argument('--replace', action='store_true')
    options.add_argument('--check', action='store_true')
    args = parser.parse_args()
    plain(OUT).mkdir(parents=True, exist_ok=True)
    version = plain(ROOT / 'src/main/resources/launcher-version.txt').read_text(encoding='utf-8').strip()
    if not re.fullmatch(r'(0|[1-9][0-9]{0,8})(\.(0|[1-9][0-9]{0,8})){2}', version):
        parser.error('invalid launcher-version.txt')
    base = f'VIctoryLauncher-v{version}-windows-x64'
    archives = dict(zip((f'{base}-launcher-source.zip', f'{base}-dependency-sources.zip'), inventory()))
    receipt = f'{base}-source-checksums.txt'
    for name in (*archives, receipt):
        path = plain(OUT / name)
        if path.exists() and not args.replace and not args.check:
            parser.error(f'{path.name} exists; use --check or explicitly use --replace')
    with tempfile.TemporaryDirectory(dir=OUT) as temp:
        directory = OUT if args.check else Path(temp)
        rows = []
        for name, items in archives.items():
            path = directory / name
            if args.check:
                for src, h, size in items.values():
                    if file_hash(src) != (h, size):
                        raise ValueError(f'wrong staged source: {src}')
            else:
                build(path, items)
            verify(path, items)
            h, size = file_hash(path); rows.append(f'{h}  {size}  {name}\n')
        content = ('# SHA-256  bytes  filename\n' + ''.join(rows)).encode('ascii')
        if args.check:
            if (OUT / receipt).read_bytes() != content:
                raise ValueError('invalid source receipt')
        else:
            (directory / receipt).write_bytes(content)
            for name in (*archives, receipt):
                os.replace(directory / name, OUT / name)
        print(content.decode('ascii'), end='')


if __name__ == '__main__':
    main()
