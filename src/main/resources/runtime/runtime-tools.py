"""PYWORK container helpers. No systemd, no host process discovery, no schema changes."""
from __future__ import annotations
import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path, PurePosixPath
import shutil
import subprocess
import sys
import tarfile
import tempfile
import urllib.request

ROOT = Path('/srv/project')
VENV = Path('/opt/pywork/venv')
WORKSPACE = Path('/opt/pywork/workspace')

def release_path(release: str) -> Path:
    if not release or not all(c.isalnum() or c in '-_.' for c in release) or release in {'.', '..'}:
        raise ValueError('Invalid release identifier')
    staging = WORKSPACE / '.staging'
    if staging.is_symlink():
        raise ValueError('.staging must not be a symlink')
    path = staging / release
    if path.is_symlink():
        raise ValueError('Release directory must not be a symlink')
    return path

def stage(args):
    release = release_path(args.release)
    release.mkdir(parents=True, exist_ok=False)
    raw = release / 'unpacked'
    raw.mkdir()
    with tarfile.open('/opt/pywork/incoming.tar', 'r:*') as archive:
        members = archive.getmembers()
        if len(members)>20000 or sum(m.size for m in members)>2147483648 or any(m.size>536870912 for m in members):
            raise ValueError('Archive exceeds entry/expanded-size limits')
        for m in members:
            path = PurePosixPath(m.name)
            if path.is_absolute() or '..' in path.parts or '\\' in m.name or not (m.isfile() or m.isdir()):
                raise ValueError(f'Unsafe tar member: {m.name}')
        for m in members:
            if PurePosixPath(m.name).parts in [(), ('.',)]:
                continue
            target = raw.joinpath(*PurePosixPath(m.name).parts)
            if m.isdir():
                target.mkdir(parents=True, exist_ok=True)
            else:
                target.parent.mkdir(parents=True, exist_ok=True)
                with archive.extractfile(m) as src, target.open('xb') as dst:
                    shutil.copyfileobj(src, dst)
                target.chmod(0o755 if m.mode & 0o111 else 0o644)
    def is_payload(path):
        return any((path / item).is_file() for item in ('main.py', 'pyproject.toml', 'requirements.txt'))
    if is_payload(raw):
        payload = raw
    else:
        candidates = [p for p in raw.iterdir() if p.is_dir() and is_payload(p)]
        if len(candidates) != 1:
            raise ValueError('Package must have one project root')
        payload = candidates[0]
    code = release / 'code'
    if payload == raw:
        raw.rename(code)
    else:
        payload.rename(code)
        shutil.rmtree(raw)
    for name in ('.venv', '.venv-container', '.env', '.git', '.codex', 'outputs', '.shipyard-runtime-receipt.json'):
        item = code / name
        if item.is_dir():
            shutil.rmtree(item)
        elif item.exists() or item.is_symlink():
            item.unlink()
    # The launcher mounts its generic environment file here at runtime.
    # A regular mountpoint also works when code is mounted at a fixed root.
    (code / '.env').touch(mode=0o600)
    with Path('/opt/pywork/incoming.tar').open('rb') as source:
        archive_sha256 = hashlib.file_digest(source, 'sha256').hexdigest()
    (code / '.shipyard-runtime-receipt.json').write_text(json.dumps({'release': args.release, 'archive_sha256': archive_sha256}, indent=2))
    print(f'STAGED: {release}', flush=True)

def invoke(command, **kwargs):
    print('RUNNING:', Path(str(command[0])).name, flush=True)
    subprocess.run([str(c) for c in command], check=True, **kwargs)

def prepare(args):
    release = release_path(args.release)
    code = ROOT
    venv = VENV
    uv = '/usr/local/bin/uv'
    env = os.environ.copy()
    env.update(UV_PROJECT_ENVIRONMENT=str(venv), UV_LINK_MODE='copy', UV_PYTHON_DOWNLOADS='never')
    portable = None
    wheel_stage = os.environ.get('SHIPYARD_DEPENDENCY_WHEEL_STAGE')
    expected_mode = os.environ.get('SHIPYARD_DEPENDENCY_MODE') or None
    bundle = code / '.shipyard-dependencies'
    if expected_mode and not (bundle / 'manifest.json').is_file():
        raise ValueError(f'Artifact declares {expected_mode} dependencies but .shipyard-dependencies/manifest.json '
                         'is missing. Run the application artifact from the imported release ZIP.')
    if bundle.exists():
        if not (code / 'pyproject.toml').is_file():
            raise ValueError('Bundled dependencies require an application pyproject.toml')
        helper = Path('/opt/pywork/dependency-bundle.py')
        spec = importlib.util.spec_from_file_location('dependency_bundle', helper)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        archive_sha256 = json.loads((code / '.shipyard-runtime-receipt.json').read_text())['archive_sha256']
        delta_wheels = Path('/opt/pywork/delta-wheels')
        portable = module.prepare_bundle(code, WORKSPACE, archive_sha256, expected_mode=expected_mode,
                                         repository=delta_wheels if delta_wheels.is_dir() else None)
        print('DEPENDENCY_SOURCE=bundle', flush=True)
    manifest = code / 'pyproject.toml'
    if manifest.exists():
        if not (code/'uv.lock').exists():
            raise ValueError('uv.lock is required when pyproject.toml exists')
        install = [uv, 'sync', '--locked', '--no-dev', '--no-install-project', '--python', '/usr/local/bin/python3', '--project', code]
        if wheel_stage:
            stage = Path(wheel_stage)
            receipt = json.loads((code / '.shipyard-runtime-receipt.json').read_text())
            wheels = json.loads((stage / 'managed-wheels.json').read_text())
            if (wheels.get('archiveSha256') != receipt['archive_sha256']
                    or wheels.get('imageId') != os.environ.get('SHIPYARD_DEPENDENCY_IMAGE_ID')):
                raise ValueError('Managed wheel set does not match the staged application and image')
            print('DEPENDENCY_SOURCE=managed-wheelhouse', flush=True)
            with tempfile.TemporaryDirectory(prefix='shipyard-install-cache-') as empty_cache:
                install_env = dict(env, UV_CACHE_DIR=empty_cache, UV_NO_CONFIG='true')
                invoke([uv, 'venv', '--python', '/usr/local/bin/python3', venv], env=install_env)
                invoke([uv, 'pip', 'sync', '--offline', '--no-index', '--only-binary', ':all:',
                        '--find-links', stage / 'wheels', '--require-hashes', '--allow-empty-requirements',
                        '--python', venv / 'bin/python', stage / 'wheel-requirements.txt'], env=install_env)
        elif portable:
            # Index overrides on uv sync invalidate source metadata in a valid lock.
            # Validate/export the unchanged lock first, then install its hashed pins.
            pinned = release / 'dependency-requirements.txt'
            invoke([uv, 'export', '--locked', '--offline', '--no-dev', '--no-emit-project',
                    '--no-emit-workspace', '--no-header', '--no-annotate', '--project', code,
                    '--output-file', pinned], env=env)
            module.add_wheel_hashes(pinned, portable)
            invoke([uv, 'venv', '--python', '/usr/local/bin/python3', venv], env=env)
            invoke([uv, 'pip', 'sync', '--offline', '--no-index', '--find-links', portable,
                    '--require-hashes', '--python', venv / 'bin/python', pinned], env=env)
        elif os.environ.get('SHIPYARD_DEPENDENCY_RESOURCES'):
            # Export preserves registry identities in the original uv.lock.
            resources = Path(os.environ['SHIPYARD_DEPENDENCY_RESOURCES'])
            print('DEPENDENCY_SOURCE=repository', flush=True)
            spec = importlib.util.spec_from_file_location('dependency_bundle', '/opt/pywork/dependency-bundle.py')
            module = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(module)
            pinned = release / 'dependency-requirements.txt'
            invoke([uv, 'export', '--locked', '--offline', '--no-dev', '--no-emit-project',
                    '--no-emit-workspace', '--no-header', '--no-annotate', '--project', code,
                    '--output-file', pinned], env=env)
            invoke([uv, 'venv', '--python', '/usr/local/bin/python3', venv], env=env)
            module.add_repository_hashes(pinned, resources)
            repository_install = [uv, 'pip', 'sync', '--find-links', resources,
                                  '--require-hashes', '--python', venv / 'bin/python']
            if args.offline:
                repository_install += ['--offline', '--no-index']
            invoke(repository_install + [pinned], env=env)
        else:
            if args.offline:
                install.append('--offline')
            invoke(install, env=env)
    elif (code/'requirements.txt').is_file():
        invoke([uv, 'venv', '--python', '/usr/local/bin/python3', venv], env=env)
        install = [uv, 'pip', 'sync', '--python', venv/'bin/python']
        if os.environ.get('SHIPYARD_DEPENDENCY_RESOURCES'):
            install += ['--find-links', os.environ['SHIPYARD_DEPENDENCY_RESOURCES']]
            if args.offline:
                install.append('--no-index')
        if args.offline:
            install.append('--offline')
        invoke(install + [code/'requirements.txt'], env=env)
    else:
        raise ValueError('No dependency manifest in package')
    invoke([uv, 'pip', 'check', '--python', venv/'bin/python'], env=env)
    print(f'DEPENDENCIES_READY: {release}', flush=True)

def smoke(args):
    release_path(args.release)
    invoke([VENV/'bin/python', '-c', 'import sys; print("PYTHON_RUNTIME_READY", sys.version.split()[0])'])

def configuration(args):
    release_path(args.release)
    (WORKSPACE/'config').mkdir(parents=True, exist_ok=True)
    config = WORKSPACE/'config/.env'
    if not config.exists():
        config.touch(mode=0o600)
    print('CONFIGURATION_READY: values not printed', flush=True)


def run(args):
    command = args.command
    if command and command[0] == '--':
        command = command[1:]
    if not command or '/' in command[0] or command[0] in {'.', '..'}:
        raise ValueError('Use an executable name such as python after --')
    venv = VENV
    os.environ['PATH'] = str(venv/'bin')+':'+os.environ['PATH']
    os.environ['VIRTUAL_ENV'] = str(venv)
    os.environ['UV_PROJECT_ENVIRONMENT'] = str(venv)
    sys.path.insert(0, str(venv/'lib/python3.11/site-packages'))
    # dotenv support is optional; explicit container environment always wins.
    try:
        from dotenv import load_dotenv
    except ImportError:
        load_dotenv = None
    if load_dotenv is not None:
        load_dotenv(ROOT/'.env', override=False)
    os.environ['HOST'] = '0.0.0.0'
    os.environ['PORT'] = str(args.port)
    os.environ['PYTHONUNBUFFERED'] = '1'
    os.environ.pop('PYTHONHOME', None)
    os.chdir(ROOT)
    binary = venv/'bin'/command[0]
    os.execv(str(binary), [str(binary), *command[1:]])

def health(args):
    url=f'http://127.0.0.1:{args.port}{args.path}'
    opener=urllib.request.build_opener(urllib.request.ProxyHandler({}))
    with opener.open(url, timeout=3) as response:
        response.read(4096)
        if response.status != 200:
            raise ValueError('Health endpoint did not return 200')
    print('HEALTH_OK', flush=True)

def main():
    parser=argparse.ArgumentParser()
    sub=parser.add_subparsers(dest='action',required=True)
    for action in ('stage','prepare','smoke','configuration','run'):
        p=sub.add_parser(action)
        if action != 'run':
            p.add_argument('--release',required=True)
        if action=='prepare':
            p.add_argument('--offline',action='store_true')
        if action=='run':
            p.add_argument('--port',type=int,default=18120)
            p.add_argument('command',nargs=argparse.REMAINDER)
    p=sub.add_parser('health')
    p.add_argument('--port',type=int,default=18120)
    p.add_argument('--path',default='/health')
    args=parser.parse_args()
    try:
        globals()[args.action](args)
    except Exception as exc:
        print(f'ERROR: {type(exc).__name__}: {exc}',file=sys.stderr,flush=True)
        raise SystemExit(2)

if __name__ == '__main__':
    main()
