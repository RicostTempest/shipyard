# @author xiesong
# @date 2026-11-19
# @description 将 uv 原始缓存转换为带来源摘要的标准 Wheel，不修改缓存或执行包代码
from __future__ import annotations
import base64
import csv
from email.parser import BytesParser
import hashlib
import io
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import stat
import zipfile
from pip._vendor import msgpack
from pip._vendor.packaging.utils import parse_wheel_filename, canonicalize_name

MAX_FILE = 500 * 1024 ** 2
MAX_EXPANDED = 2 * 1024 ** 3


def digest(path):
    h = hashlib.sha256()
    with path.open('rb') as stream:
        for data in iter(lambda: stream.read(1024 * 1024), b''):
            h.update(data)
    return h.hexdigest()


def safe_name(name):
    path = PurePosixPath(name)
    if not name or path.is_absolute() or '..' in path.parts or '\\' in name or ':' in name:
        raise ValueError('Unsafe cache member: ' + name)
    return path


def cached_object(file):
    if file.is_symlink() or file.stat().st_size > 2 * 1024 ** 2:
        raise ValueError('Invalid cache reference')
    unpacker = msgpack.Unpacker(raw=False, max_buffer_size=2 * 1024 ** 2)
    unpacker.feed(file.read_bytes())
    value = next(unpacker)  # .http appends opaque HTTP metadata after the first object.
    if isinstance(value, list) and len(value) == 2 and isinstance(value[0], list):
        value = value[1]  # .rev wraps the archive in a timestamp tuple.
    if not isinstance(value, list) or len(value) < 2 or not isinstance(value[0], str) or not re.fullmatch(r'[A-Za-z0-9_-]{8,128}', value[0]):
        raise ValueError('Unsupported cache reference format')
    hashes = [entry['Sha256'] for entry in value[1] if isinstance(entry, dict) and isinstance(entry.get('Sha256'), str) and re.fullmatch(r'[a-f0-9]{64}', entry['Sha256'])]
    return value, sorted(set(hashes))


def fail_scan(error):
    raise error


def regular_tree(directory):
    files = []
    size = 0
    for current, directories, names in os.walk(directory, followlinks=False, onerror=fail_scan):
        for name in directories:
            if (Path(current) / name).is_symlink():
                raise ValueError('Symlink inside cached wheel')
        for name in names:
            file = Path(current) / name
            if not stat.S_ISREG(file.lstat().st_mode):
                raise ValueError('Nonregular cache member')
            relative = file.relative_to(directory).as_posix()
            safe_name(relative)
            if '__pycache__' in file.parts or file.suffix == '.pyc':
                continue
            size += file.stat().st_size
            if len(files) >= 20000 or size > MAX_EXPANDED or file.stat().st_size > MAX_FILE:
                raise ValueError('Cached wheel exceeds limits')
            files.append(file)
    return sorted(files)


def rebuild(directory, output, filename=None):
    files = regular_tree(directory)
    metadata = [file for file in files if file.name == 'METADATA' and file.parent.name.endswith('.dist-info') and file.parent.parent == directory]
    if len(metadata) != 1:
        raise ValueError('Exactly one top-level METADATA is required')
    info = metadata[0].parent
    for file in (metadata[0], info / 'WHEEL', info / 'RECORD'):
        if file not in files or file.stat().st_size > 1024 ** 2:
            raise ValueError('Missing or oversized wheel metadata')
    meta = BytesParser().parsebytes(metadata[0].read_bytes())
    wheel = BytesParser().parsebytes((info / 'WHEEL').read_bytes())
    if not meta['Name'] or not meta['Version'] or wheel['Wheel-Version'] != '1.0':
        raise ValueError('Invalid wheel metadata')
    if filename is None:
        tags = wheel.get_all('Tag', [])
        parts = [tag.split('-') for tag in tags]
        if not parts or any(len(tag) != 3 for tag in parts):
            raise ValueError('Invalid wheel tags')
        compressed = ['.'.join(sorted({tag[i] for tag in parts})) for i in range(3)]
        stem = info.name[:-len('.dist-info')]
        build = wheel.get('Build')
        filename = stem + ('-' + build if build else '') + '-' + '-'.join(compressed) + '.whl'
    parsed_name, parsed_version, _, _ = parse_wheel_filename(filename)
    if canonicalize_name(meta['Name']) != parsed_name or str(parsed_version) != meta['Version']:
        raise ValueError('Wheel filename and metadata disagree')
    seen = set()
    for row in csv.reader(io.StringIO((info / 'RECORD').read_text(encoding='utf-8'))):
        if len(row) != 3:
            raise ValueError('Malformed wheel RECORD')
        name, checksum, size = row
        relative = safe_name(name).as_posix()
        if relative in seen:
            raise ValueError('Duplicate RECORD entry')
        seen.add(relative)
        file = directory.joinpath(*PurePosixPath(relative).parts)
        if file not in files:
            raise ValueError('Missing RECORD member: ' + relative)
        if file == info / 'RECORD':
            if checksum or size:
                raise ValueError('RECORD must not hash itself')
            continue
        algorithm, expected = checksum.split('=', 1)
        if algorithm not in ('sha256', 'sha384', 'sha512'):
            raise ValueError('Missing or weak RECORD digest: ' + relative)
        h = hashlib.new(algorithm)
        with file.open('rb') as stream:
            for data in iter(lambda: stream.read(1024 * 1024), b''):
                h.update(data)
        if base64.urlsafe_b64encode(h.digest()).rstrip(b'=').decode() != expected or str(file.stat().st_size) != size:
            raise ValueError('RECORD integrity mismatch: ' + relative)
    expected_files = {file.relative_to(directory).as_posix() for file in files}
    if seen != expected_files:
        raise ValueError('Wheel contains unrecorded members')
    destination = output / filename
    temporary = output / (filename + '.tmp')
    try:
        with zipfile.ZipFile(temporary, 'w', compression=zipfile.ZIP_DEFLATED) as archive:
            for file in files:
                entry = zipfile.ZipInfo(file.relative_to(directory).as_posix(), date_time=(1980, 1, 1, 0, 0, 0))
                entry.compress_type = zipfile.ZIP_DEFLATED
                entry.external_attr = (stat.S_IFREG | (0o755 if file.stat().st_mode & 0o111 else 0o644)) << 16
                with file.open('rb') as source, archive.open(entry, 'w') as target:
                    shutil.copyfileobj(source, target)
        if temporary.stat().st_size > MAX_FILE:
            raise ValueError('Rebuilt wheel exceeds 500 MiB')
        if destination.exists() and digest(destination) != digest(temporary):
            raise ValueError('Conflicting wheels with the same filename: ' + filename)
        os.replace(temporary, destination)
    finally:
        temporary.unlink(missing_ok=True)
    return destination


def migrate(cache, output, *, locked_hashes=None, repository=None):
    output.mkdir(parents=True, exist_ok=True)
    cache = cache.resolve(strict=True)
    archives = {p.name: p for bucket in cache.glob('archive-v*') if bucket.is_dir() and not bucket.is_symlink() for p in bucket.iterdir() if p.is_dir() and not p.is_symlink()}
    sources = {}
    unverified = {}
    errors = []
    def issue(path, reason, filename=None, hashes=()):
        if len(errors) >= 5000:
            raise ValueError('Too many cache issues')
        item = {'entry': path.relative_to(cache).as_posix(), 'reason': str(reason)[:512]}
        if filename and isinstance(filename, str) and len(filename) <= 255:
            item['fileName'] = filename
        if hashes:
            item['sourceHashes'] = sorted(hashes)[:100]
        errors.append(item)

    def reference(archive, hashes, filename=None):
        resolved = archive.resolve(strict=True)
        if resolved not in archives.values():
            raise ValueError('Cache reference escapes archive storage')
        current = sources.setdefault(resolved, {'hashes': set(), 'filename': filename})
        current['hashes'].update(hashes if locked_hashes is None else locked_hashes.intersection(hashes))
        if filename:
            current['filename'] = filename
    scanned = 0
    for current, directories, names in os.walk(cache, followlinks=False, onerror=fail_scan):
        directories[:] = [name for name in directories if not (Path(current) / name).is_symlink() and not name.startswith(('archive-v', '.git'))]
        if Path(current) == cache:
            directories[:] = [name for name in directories if name.startswith(('wheels-v', 'sdists-v'))]
        for name in sorted(names):
            scanned += 1
            if scanned > 200000:
                raise ValueError('Cache exceeds migration scan limit')
            file = Path(current) / name
            if file.is_symlink() or not file.is_file():
                continue
            if name.endswith(('.http', '.rev')) and any(
                    part.startswith(('wheels-v', 'sdists-v')) for part in file.relative_to(cache).parts):
                filename, hashes = None, []
                try:
                    value, hashes = cached_object(file)
                    if not hashes and locked_hashes is None and len(value) >= 3 and isinstance(value[2], str) and value[2].endswith('.whl'):
                        if value[0] in archives:
                            unverified[archives[value[0]]] = value[2]
                        else:
                            issue(file, '缺少来源摘要和归档', value[2])
                    if not hashes or (locked_hashes is not None and not locked_hashes.intersection(hashes)):
                        continue
                    if any(part.startswith('wheels-v') for part in file.relative_to(cache).parts):
                        if len(value) < 3 or not isinstance(value[2], str) or not value[2].endswith('.whl'):
                            continue
                        filename = value[2]
                        name = safe_name(filename)
                        if name.name != value[2] or (repository is not None and (repository / name).exists()):
                            continue
                        if value[0] not in archives:
                            raise ValueError('Referenced wheel archive is missing')
                        reference(archives[value[0]], hashes, value[2])
                    elif name.startswith('revision.') and any(part.startswith('sdists-v') for part in file.relative_to(cache).parts):
                        revision = file.parent / value[0]
                        if revision.is_symlink() or not revision.is_dir():
                            continue
                        for wheel in revision.iterdir():
                            if wheel.name != 'src' and wheel.is_dir():
                                reference(wheel, hashes)
                except (ValueError, OSError, StopIteration, TypeError) as error:
                    issue(file, error, filename, hashes)
    entries = []
    for archive, source in sorted(sources.items()):
        try:
            wheel = rebuild(archive, output, source['filename'])
            if repository is not None and (repository / wheel.name).exists():
                wheel.unlink()
                continue
            entries.append({'fileName': wheel.name, 'sha256': digest(wheel), 'sourceHashes': sorted(source['hashes'])})
        except (ValueError, OSError, KeyError) as error:
            issue(archive, error, source['filename'], source['hashes'])
    orphaned = set(archives.values()) - sources.keys()
    unknown = len(orphaned)
    if locked_hashes is None:
        for archive in sorted(orphaned):
            identity = next((d.name for d in archive.glob('*.dist-info') if not d.is_symlink()), None)
            issue(archive, '没有可验证的来源摘要' + (' · ' + identity if identity else ''), unverified.get(archive))
    return {'entries': entries, 'scanned': len(archives), 'unreferenced': unknown, 'errors': errors,
            'note': '只有来源摘要和 RECORD 内容校验通过的缓存可迁移。'}


if __name__ == '__main__':
    result = migrate(Path('/uv-cache'), Path('/work/wheels'))
    Path('/work/migration-result.json').write_text(json.dumps(result, ensure_ascii=False), encoding='utf-8')
    print(json.dumps({'rebuilt': len(result['entries']), 'unreferenced': result['unreferenced'], 'errors': len(result['errors'])}))
