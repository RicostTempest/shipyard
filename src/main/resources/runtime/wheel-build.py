"""Probe build requirements without importing the source. Execute in a separate offline container."""
import email
import json
import os
import platform
import subprocess
import sys
import tarfile
import tomllib
import zipfile
from importlib import metadata
from pathlib import Path

from pip._vendor.packaging.requirements import Requirement
from pip._vendor.packaging.specifiers import SpecifierSet
from pip._vendor.packaging.tags import sys_tags
from pip._vendor.packaging.utils import canonicalize_name, parse_wheel_filename

root = Path('/inputs')
deps = root / 'deps'
mode, target = sys.argv[1:3]
tags = {tag: i for i, tag in enumerate(sys_tags())}


def requirements(source):
    with (zipfile.ZipFile(source) if source.suffix == '.zip' else tarfile.open(source, 'r:gz')) as archive:
        zipped = isinstance(archive, zipfile.ZipFile)
        for item in archive.namelist() if zipped else archive:
            name = item if zipped else item.name
            if name.count('/') == 1 and name.endswith('/pyproject.toml'):
                with (archive.open(item) if zipped else archive.extractfile(item)) as stream:
                    config = tomllib.loads(stream.read(1024 * 1024).decode())
                return config.get('build-system', {}).get('requires', ['setuptools>=40.8.0', 'wheel'])
    return ['setuptools>=40.8.0', 'wheel']


def compatible(filename, req):
    name, version, _, supported = parse_wheel_filename(filename)
    if name == canonicalize_name(req.name) and version in req.specifier and supported & tags.keys():
        return version, -min(tags[t] for t in supported if t in tags)


def probe(source):
    pending = [(r, '') for r in requirements(source)]
    seen = set()
    while pending:
        raw, extra = pending.pop()
        req = Requirement(raw)
        if req.url:
            raise ValueError('禁止直接 URL 构建依赖')
        if req.marker and not req.marker.evaluate({'extra': extra}):
            continue
        if str(req) in seen:
            continue
        seen.add(str(req))
        if len(seen) > 200:
            raise ValueError('构建依赖过多')
        try:
            if metadata.version(req.name) in req.specifier and not req.extras:
                continue
        except metadata.PackageNotFoundError:
            pass
        staged = next((p for p in deps.glob('*.whl') if compatible(p.name, req)), None)
        if not staged:
            choices = []
            for row in json.loads((root / 'choices.json').read_text()):
                try:
                    score = compatible(row['fileName'], req)
                    if score and platform.python_version() in SpecifierSet(row.get('requiresPython') or ''):
                        choices.append((score, row['sha256']))
                except ValueError:
                    continue
            return {'name': canonicalize_name(req.name), 'requirement': str(req),
                    'sha': max(choices)[1] if choices else ''}
        with zipfile.ZipFile(staged) as archive:
            info = next(n for n in archive.namelist() if n.endswith('.dist-info/METADATA'))
            with archive.open(info) as stream:
                headers = email.message_from_bytes(stream.read(1024 * 1024))
        pending.extend((r, e) for r in headers.get_all('Requires-Dist', []) for e in req.extras | {''})
    return {}


if mode == 'probe':
    print(json.dumps(probe(root / target)))
elif mode == 'build':
    env = dict(os.environ, PIP_NO_INDEX='1', PIP_DISABLE_PIP_VERSION_CHECK='1', PIP_NO_CACHE_DIR='1')
    wheels = sorted(deps.glob('*.whl'))
    if wheels:
        subprocess.run([sys.executable, '-I', '-m', 'pip', 'install', '--no-deps', '--target', '/tmp/tools',
                        *map(str, wheels)], env=env, check=True)
        env['PYTHONPATH'] = '/tmp/tools'
    subprocess.run([sys.executable, '-m', 'pip', 'wheel', '--no-deps', '--no-build-isolation',
                    '--wheel-dir', '/out', str(root / target)], env=env, check=True)
elif mode == 'verify':
    wheel = Path('/out') / target
    _, _, _, supported = parse_wheel_filename(target)
    if not supported & tags.keys():
        raise ValueError('Wheel 标签与目标架构不兼容')
    subprocess.run([sys.executable, '-I', '-m', 'pip', 'install', '--dry-run', '--ignore-installed',
                    '--no-index', '--no-deps', '--no-cache-dir', str(wheel)], check=True)
