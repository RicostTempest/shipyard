# @author xiesong
# @date 2026-11-19
# @description 在目标运行镜像内生成、校验和导入可移植 wheel 依赖包
"""Shipyard portable wheel bundles, executed only inside the selected runtime image."""
from __future__ import annotations
import argparse
import hashlib
from email.parser import BytesParser
import io
import json
import os
from pathlib import Path, PurePosixPath
import platform
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import zipfile

MARKER = '.shipyard-dependencies'
MAX_BYTES = 2 * 1024 ** 3
MAX_FILES = 20000

def no_links(path):
    for p in [path, *path.parents]:
        if p.is_symlink():
            raise ValueError('Dependency resource path must not contain symlinks')

def digest(file):
    h = hashlib.sha256()
    with Path(file).open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            h.update(block)
    return h.hexdigest()

def safe_name(name):
    p = PurePosixPath(name)
    if not name or p.is_absolute() or '..' in p.parts or '\\' in name or ':' in name:
        raise ValueError('Unsafe archive member')
    return p

def unpack(source, destination, *, allow_requirements=False, dependency_metadata=None, extract_wheels=False):
    destination.mkdir(parents=True, exist_ok=True)
    with tarfile.open(source, 'r:*') as archive:
        members = archive.getmembers()
        if len(members) > MAX_FILES or sum(m.size for m in members) > MAX_BYTES:
            raise ValueError('Application archive exceeds limits')
        for m in members:
            p = safe_name(m.name)
            if not (m.isdir() or m.isfile()) or m.size > 536870912:
                raise ValueError('Links and oversized archive members are forbidden')
            if dependency_metadata is not None:
                if m.isfile() and p.parent.name == 'wheels' and p.parent.parent.name == MARKER:
                    if p in dependency_metadata:
                        raise ValueError('Duplicate embedded wheel: ' + p.name)
                    dependency_metadata[p] = m.size
                    if not extract_wheels:
                        continue
                elif not m.isfile() or not (p.name in {'pyproject.toml', 'uv.lock', 'requirements.txt', 'uv.toml'}
                                          or (p.name == 'manifest.json' and p.parent.name == MARKER)):
                    continue
            target = destination.joinpath(*p.parts)
            if m.isdir():
                target.mkdir(parents=True, exist_ok=True)
            else:
                target.parent.mkdir(parents=True, exist_ok=True)
                with archive.extractfile(m) as src, target.open('xb') as dst:
                    shutil.copyfileobj(src, dst)
                target.chmod(0o755 if m.mode & 0o111 else 0o644)
    def project(path):
        return (path / 'pyproject.toml').is_file() or (allow_requirements and (path / 'requirements.txt').is_file())

    candidates = [destination] if project(destination) else [p for p in destination.iterdir() if p.is_dir() and project(p)]
    if len(candidates) != 1 or ((candidates[0] / 'pyproject.toml').is_file()
                                and not (candidates[0] / 'uv.lock').is_file()):
        raise ValueError('Exactly one Python project with pyproject.toml and uv.lock is required')
    return candidates[0]

def runtime_identity():
    return {'python': platform.python_version(), 'implementation': platform.python_implementation(), 'system': platform.system(), 'machine': platform.machine(), 'libc': list(platform.libc_ver())}

class NonRegistryRequirements(ValueError):
    """A project depends on distributions managed outside a package index."""


def requirements(code, output, *, offline=False):
    subprocess.run(['/usr/local/bin/uv', 'export', '--locked', '--no-dev', '--no-emit-workspace', '--no-emit-project', '--no-header', '--no-annotate', '--emit-index-url', '--format', 'requirements-txt', '--project', str(code), '--output-file', str(output), *(['--offline'] if offline else [])], check=True, stdout=subprocess.DEVNULL)
    text = output.read_text()
    package_lines = '\n'.join(line for line in text.splitlines() if not line.startswith(('--index-url ', '--extra-index-url ')))
    if re.search(r'(^|\s)(?:https?://|git\+|file:|/)|^\s*-e\s', package_lines, re.M):
        raise NonRegistryRequirements('Portable bundles currently require pinned registry packages; URL, editable and path dependencies are unsupported')
    return text

def collect_wheels(pinned, destination, offline=False, *, resources=Path('/wheel-resources'), built_sources=None):
    """Download locked distributions and build source-only wheels in the target image."""
    links = ['--find-links', resources.as_posix()] if offline or resources.is_dir() else []
    downloaded = destination.with_name(destination.name + '-distributions')
    downloaded.mkdir()
    destination.mkdir()
    command = [sys.executable, '-m', 'pip', 'download', '--disable-pip-version-check', '--no-cache-dir',
               '--no-deps', '--prefer-binary', '--require-hashes', '-r', str(pinned),
               '-d', str(downloaded)]
    # The compatible wheels have already been selected by digest. A same-name,
    # different local wheel must not shadow an upstream file locked by its hash.
    if offline or built_sources is None:
        command += links
    if offline:
        command += ['--no-index']
    subprocess.run(command, check=True, stdout=subprocess.DEVNULL)
    built = set()
    # Use the same index options for isolated source builds as for locked downloads.
    indexes = []
    for line in pinned.read_text().splitlines():
        if line.startswith(('--index-url ', '--extra-index-url ')):
            indexes.extend(line.split(maxsplit=1))
    for source in sorted(downloaded.iterdir()):
        if source.suffix == '.whl':
            shutil.copyfile(source, destination / source.name)
            continue
        print('Building locked source distribution: ' + source.name, flush=True)
        build_dir = downloaded / (source.name + '-wheels')
        build_dir.mkdir()
        build_command = [sys.executable, '-m', 'pip', 'wheel', '--disable-pip-version-check', '--no-cache-dir',
                         '--no-deps', '--wheel-dir', str(build_dir), *indexes, str(source)]
        build_command += links
        if offline:
            build_command += ['--no-index']
        subprocess.run(build_command, check=True, stdout=subprocess.DEVNULL)
        wheels = list(build_dir.iterdir())
        if len(wheels) != 1 or wheels[0].suffix != '.whl':
            raise ValueError('Source distribution must build exactly one wheel: ' + source.name)
        wheel = wheels[0]
        built.add(digest(wheel))
        if built_sources is not None:
            built_sources[wheel.name] = [digest(source)]
        shutil.copyfile(wheel, destination / wheel.name)
    return built


def repository_file(resources, sha, name):
    variant = resources / '.variants' / sha / name
    no_links(variant)
    return variant if variant.is_file() else resources / name


def repository_wheel_provenance(resources, required=None):
    """Validate server-owned wheel provenance before using an original lock digest."""
    resources = Path(resources)
    mappings = resources / '.shipyard-cache'
    if not mappings.exists():
        return {}
    no_links(mappings)
    provenance = {}
    files = sorted(mappings.glob('*.json'))
    if len(files) > 5000:
        raise ValueError('Too many migrated cache mappings')
    for file in files:
        no_links(file)
        if file.stat().st_size > 131072 or not re.fullmatch(r'[a-f0-9]{64}\.json', file.name):
            raise ValueError('Invalid migrated cache mapping')
        info = json.loads(file.read_text(encoding='utf-8'))
        sha = file.stem
        name = info.get('fileName', '')
        if info.get('origin') not in ('CACHE_REBUILT', 'BUILT') or info.get('sha256') != sha or info.get('id') != sha:
            raise ValueError('Invalid migrated cache provenance')
        if not name.endswith('.whl') or safe_name(name).name != name:
            raise ValueError('Invalid migrated cache filename')
        hashes = info.get('sourceHashes')
        if not isinstance(hashes, list) or not hashes or len(hashes) > 100 or any(not isinstance(h, str) or not re.fullmatch(r'[a-f0-9]{64}', h) for h in hashes):
            raise ValueError('Invalid original cache digests')
        if required is not None and sha not in required and not required.intersection(hashes):
            continue
        wheel = repository_file(resources, sha, name)
        no_links(wheel)
        if not wheel.is_file():
            continue
        if wheel.stat().st_size != info.get('size') or digest(wheel) != sha:
            raise ValueError('Migrated cache wheel has changed: ' + name)
        # Name/version come from the same validated archive as the migration index.
        with zipfile.ZipFile(wheel) as archive:
            metadata = [entry for entry in archive.infolist() if entry.filename.count('/') == 1 and entry.filename.endswith('.dist-info/METADATA')]
            if len(metadata) != 1 or metadata[0].file_size > 1024 * 1024:
                raise ValueError('Invalid migrated wheel metadata')
            meta = BytesParser().parsebytes(archive.read(metadata[0]))
        if meta['Name'] != info.get('name') or meta['Version'] != info.get('version'):
            raise ValueError('Migrated wheel identity does not match provenance')
        provenance[wheel] = info
    return provenance


def add_repository_hashes(pinned, resources):
    candidates = {}
    for info in repository_wheel_provenance(resources).values():
        key = (re.sub(r'[-_.]+', '-', info['name']).lower(), info['version'])
        candidates.setdefault(key, []).append((info['sha256'], set(info['sourceHashes'])))
    return add_rebuilt_hashes(pinned, candidates)


def add_rebuilt_hashes(pinned, candidates):
    if not candidates:
        return set()
    text = re.sub(r'\\\r?\n[ \t]*', ' ', pinned.read_text())
    accepted = set()
    lines = []
    for line in text.splitlines():
        match = re.match(r'^([A-Za-z0-9_.-]+)(?:\[[^]]+\])?==([^ ;\s]+)', line)
        if match:
            key = (re.sub(r'[-_.]+', '-', match[1]).lower(), match[2])
            locked = set(re.findall(r'--hash=sha256:([a-f0-9]{64})', line))
            for sha, original in candidates.get(key, []):
                if locked.intersection(original):
                    line += ' --hash=sha256:' + sha
                    accepted.add(sha)
        lines.append(line)
    pinned.write_text('\n'.join(lines) + '\n')
    return accepted


def add_wheel_hashes(pinned, wheelhouse):
    """Trust built wheel hashes only after prepare_bundle validated every manifest entry."""
    hashes = {}
    for wheel in wheelhouse.glob('*.whl'):
        with zipfile.ZipFile(wheel) as archive:
            metadata = [name for name in archive.namelist() if name.count('/') == 1 and name.endswith('.dist-info/METADATA')]
            if len(metadata) != 1:
                raise ValueError('Wheel must contain exactly one package metadata file')
            info = BytesParser().parsebytes(archive.read(metadata[0]))
        name = re.sub(r'[-_.]+', '-', info['Name']).lower()
        hashes.setdefault((name, info['Version']), []).append(digest(wheel))
    # Join only requirement continuations; retain markers and index directives unchanged.
    text = re.sub(r'\\\r?\n[ \t]*', ' ', pinned.read_text())
    lines = []
    for line in text.splitlines():
        match = re.match(r'^([A-Za-z0-9_.-]+)(?:\[[^]]+\])?==([^ ;\s]+)', line)
        if match:
            key = (re.sub(r'[-_.]+', '-', match[1]).lower(), match[2])
            for sha in hashes.get(key, []):
                line += ' --hash=sha256:' + sha
        lines.append(line)
    pinned.write_text('\n'.join(lines) + '\n')

def read_release(archive, dest):
    with zipfile.ZipFile(archive) as z:
        manifest = json.loads(z.read('manifest.json'))
        entries = manifest.get('artifacts', [])
        if len(entries) != 1 or not entries[0]['name'].endswith(('.tar', '.tar.gz', '.tgz')):
            raise ValueError('Select a version containing exactly one Python TAR application artifact')
        entry = entries[0]
        safe_name(entry['entry'])
        if z.getinfo(entry['entry']).file_size > 536870912:
            raise ValueError('Application archive exceeds limit')
        target = dest / 'input.tar'
        with z.open(entry['entry']) as src, target.open('wb') as dst:
            shutil.copyfileobj(src, dst)
        if digest(target) != entry['sha256']:
            raise ValueError('Application artifact checksum mismatch')
        return manifest, entry, unpack(target, dest / 'code')

def wheel_entries(meta):
    files = meta.get('files')
    if not isinstance(files, list) or len(files) > 2000:
        raise ValueError('Invalid dependency file list')
    names = set()
    for entry in files:
        if not isinstance(entry, dict):
            raise ValueError('Invalid dependency file entry')
        name, sha = entry.get('name'), entry.get('sha256')
        if (not isinstance(name, str) or safe_name(name).name != name or not name.endswith('.whl')
                or name in names or not isinstance(sha, str) or not re.fullmatch('[0-9a-f]{64}', sha)):
            raise ValueError('Invalid or duplicate wheel metadata')
        if type(entry.get('included')) is not bool or type(entry.get('size')) is not int or not 0 <= entry['size'] <= 536870912:
            raise ValueError('Invalid dependency size or inclusion flag')
        if meta['mode'] == 'FULL' and not entry['included']:
            raise ValueError('Full dependency bundle contains omitted wheels')
        names.add(name)
    return files


def embedded_wheel_names(wheel_dir):
    no_links(wheel_dir)
    # Older TARs with no included wheels did not write the empty directory.
    if not wheel_dir.exists():
        return set()
    if not wheel_dir.is_dir():
        raise ValueError('Invalid embedded wheel directory')
    return {p.name for p in wheel_dir.iterdir()}


def portable_base_wheels(code, release, lock_hash, artifact_hash, runtime):
    bundle = code / MARKER
    summary = release.get('dependencies') or {}
    if not bundle.exists() and not summary:
        return None
    manifest = bundle / 'manifest.json'
    if not manifest.is_file():
        raise ValueError('Missing dependency manifest in the selected base release')
    meta = json.loads(manifest.read_text(encoding='utf-8'))
    if (meta.get('format') != 'shipyard-python-dependencies' or meta.get('version') != 1
            or meta.get('mode') not in ('FULL', 'DELTA') or meta.get('project') != release['code']
            or meta.get('targetVersion') != release['releaseVersion'] or meta.get('lockSha256') != lock_hash
            or meta.get('originalArtifactSha256') != artifact_hash
            or (summary and any(meta.get(k) != v for k, v in summary.items() if k in meta))):
        raise ValueError('Invalid dependency manifest in the selected base release')
    if meta.get('runtime') != runtime:
        # A different runtime cannot establish the deployed wheel inventory for this export.
        return None
    files = wheel_entries(meta)
    wheel_dir = bundle / 'wheels'
    included = {f['name'] for f in files if f['included']}
    if embedded_wheel_names(wheel_dir) != included:
        raise ValueError('Embedded wheels do not match the base dependency manifest')
    for entry in files:
        if entry['included']:
            path = wheel_dir / entry['name']
            if not path.is_file() or path.stat().st_size != entry['size'] or digest(path) != entry['sha256']:
                raise ValueError('Base dependency checksum mismatch: ' + entry['name'])
    # A successfully deployed DELTA also has all its omitted wheels in the bank.
    return files


def locked_base_wheels(wheels, requirements_text):
    """Identify compatible wheel bytes explicitly pinned by a base without an inventory."""
    from pip._vendor.packaging.tags import sys_tags
    from pip._vendor.packaging.utils import canonicalize_name, parse_wheel_filename

    pins = {}
    for _, requirement, hashes in active_pins(requirements_text):
        pins.setdefault(canonicalize_name(requirement.name), []).append((requirement.specifier, hashes))
    supported = set(sys_tags())
    keys = set()
    for wheel in wheels:
        name, version, _, tags = parse_wheel_filename(wheel.name)
        if not supported.intersection(tags) or name not in pins:
            continue
        sha = digest(wheel)
        if any(version in versions and sha in hashes for versions, hashes in pins[name]):
            keys.add((wheel.name, sha, wheel.stat().st_size))
    return keys


def build(args):
    work = Path('/work')
    source = work / 'target.zip'
    (work / 'target').mkdir()
    manifest, entry, code = read_release(source, work / 'target')
    original_artifact_hash = entry.get('sourceSha256') or (manifest.get('dependencies') or {}).get('originalArtifactSha256', entry['sha256'])
    old_bundle = code / MARKER
    if old_bundle.exists():
        shutil.rmtree(old_bundle)
    elif args.mode == 'NONE':
        shutil.copyfile(source, work / 'result.zip')
        print(json.dumps({'state':'SUCCESS','files':0,'included':0}))
        return
    metadata = None
    if args.mode != 'NONE':
        export = work / 'requirements.txt'
        requirements(code, export, offline=True)
        base_hash = None
        base_wheel_keys = set()
        base_requirements = None
        base_inventory = None
        runtime = runtime_identity()
        base_version = None
        base_artifact_hash = None
        if args.mode == 'DELTA':
            (work / 'base').mkdir()
            base_manifest, base_entry, base_code = read_release(work / 'base.zip', work / 'base')
            base_artifact_hash = base_entry.get('sourceSha256') or (base_manifest.get('dependencies') or {}).get('originalArtifactSha256', base_entry['sha256'])
            if base_manifest['code'] != manifest['code'] or base_manifest['releaseVersion'] == manifest['releaseVersion']:
                raise ValueError('Delta base must be another version of the same project')
            base_hash = digest(base_code / 'uv.lock')
            base_version = base_manifest['releaseVersion']
            base_inventory = portable_base_wheels(base_code, base_manifest, base_hash, base_artifact_hash, runtime)
            base_export = work / 'base-requirements.txt'
            try:
                requirements(base_code, base_export, offline=True)
            except NonRegistryRequirements:
                if base_inventory is not None:
                    raise
            else:
                base_requirements = base_export
        bundle = code / MARKER
        wheels = bundle / 'wheels'
        wheels.mkdir(parents=True)
        if base_inventory is not None and base_requirements is not None and export.read_bytes() == base_requirements.read_bytes():
            # Identical locked requirements can keep the exact deployed wheel set, including rebuilt wheels.
            files = [dict(entry, included=False) for entry in base_inventory]
        else:
            wheelhouse = work / 'downloaded'
            export_repository_wheels(export, wheelhouse, args.offline)
            if base_inventory is not None:
                base_wheel_keys = {(f['name'], f['sha256'], f['size']) for f in base_inventory}
            elif base_requirements is not None:
                base_wheel_keys = locked_base_wheels(wheelhouse.iterdir(), base_requirements.read_text(encoding='utf-8'))
            files = []
            for wheel in sorted(wheelhouse.iterdir()):
                if wheel.suffix != '.whl':
                    raise ValueError('Only wheels may be included in a dependency bundle')
                sha, size = digest(wheel), wheel.stat().st_size
                included = (wheel.name, sha, size) not in base_wheel_keys
                files.append({'name': wheel.name, 'sha256': sha, 'size': size, 'included': included})
                if included:
                    shutil.copyfile(wheel, wheels / wheel.name)
        metadata = {'format': 'shipyard-python-dependencies', 'version': 1, 'mode': args.mode, 'project': manifest['code'], 'targetVersion': manifest['releaseVersion'], 'baseVersion': base_version, 'baseArtifactSha256': base_artifact_hash, 'baseLockSha256': base_hash, 'originalArtifactSha256': original_artifact_hash, 'lockSha256': digest(code / 'uv.lock'), 'runtime': runtime, 'runtimeImageId': args.image_id, 'files': files}
        (bundle / 'manifest.json').write_text(json.dumps(metadata, ensure_ascii=False, indent=2), encoding='utf-8')

    app = work / 'application.tar'
    with tarfile.open(app, 'w') as tar:
        if metadata is not None and not any(entry['included'] for entry in files):
            tar.add(wheels, arcname=f'{MARKER}/wheels', recursive=False)
        for f in sorted(code.rglob('*')):
            if f.is_file():
                tar.add(f, arcname=f.relative_to(code).as_posix(), recursive=False)
    entry.update(size=app.stat().st_size, sha256=digest(app), sourceSha256=original_artifact_hash)
    if metadata is not None:
        manifest['dependencies'] = {k: metadata[k] for k in ('mode', 'targetVersion', 'baseVersion', 'lockSha256', 'baseLockSha256', 'baseArtifactSha256', 'originalArtifactSha256', 'runtime', 'runtimeImageId')}
        manifest['dependencies'].update(fileCount=len(files), includedCount=sum(f['included'] for f in files))
    else:
        manifest.pop('dependencies', None)
    with zipfile.ZipFile(source) as src, zipfile.ZipFile(work / 'result.zip', 'w', compression=zipfile.ZIP_DEFLATED) as dst:
        for info in src.infolist():
            safe_name(info.filename)
            if info.filename == 'manifest.json':
                dst.writestr(info.filename, json.dumps(manifest, ensure_ascii=False, indent=2))
            elif info.filename == entry['entry']:
                dst.write(app, info.filename)
            else:
                with src.open(info) as a, dst.open(info.filename, 'w') as b:
                    shutil.copyfileobj(a, b)
    if (work / 'result.zip').stat().st_size > 500 * 1024 ** 2:
        raise ValueError('Version ZIP with dependencies exceeds the 500 MiB import limit')
    print(json.dumps({'state':'SUCCESS','files':len(files) if metadata else 0,'included':sum(f['included'] for f in files) if metadata else 0}))

def prepare_bundle(code, root, archive_sha256=None, *, expected_mode=None, embedded_sizes=None,
                   validate_only=False, repository=None, links=None):
    bundle = code / MARKER
    if not bundle.exists():
        return None
    no_links(bundle)
    no_links(bundle / 'wheels')
    no_links(bundle / 'manifest.json')
    no_links(code / 'uv.lock')
    meta = json.loads((bundle / 'manifest.json').read_text(encoding='utf-8'))
    if meta.get('format') != 'shipyard-python-dependencies' or meta.get('version') != 1 or meta.get('mode') not in ('FULL', 'DELTA'):
        raise ValueError('Unsupported dependency bundle')
    if expected_mode and meta['mode'] != expected_mode:
        raise ValueError(f'Dependency mode mismatch: release declares {expected_mode}, TAR contains {meta["mode"]}')
    runtime = runtime_identity()
    if meta['runtime'] != runtime:
        source = meta['runtime'] if isinstance(meta['runtime'], dict) else {}
        raise ValueError(f"Dependency bundle runtime mismatch: package {source.get('machine', '?')} / Python "
                         f"{source.get('python', '?')}, target {runtime['machine']} / Python {runtime['python']}. "
                         'Build the bundle in the target runtime image and architecture.')
    if meta['lockSha256'] != digest(code / 'uv.lock'):
        raise ValueError('Dependency bundle does not match target uv.lock')
    if meta.get('project') != os.environ.get('SHIPYARD_PROJECT_CODE', meta.get('project')):
        raise ValueError('Dependency bundle project mismatch')
    bank = root / '.runtime' / 'dependency-wheels'
    no_links(bank)
    no_links(bundle)
    if meta['mode'] == 'DELTA':
        current = root / 'code'
        receipt = current / '.shipyard-runtime-receipt.json'
        if not current.is_dir():
            current = root / 'current'
            receipt = current.resolve().parent / 'release.json' if current.exists() else None
        current_archive = json.loads(receipt.read_text()).get('archive_sha256') if receipt and receipt.is_file() else None
        current_lock = digest(current / 'uv.lock') if (current / 'uv.lock').is_file() else None
        replay = bool(archive_sha256) and current_archive == archive_sha256 and current_lock == meta['lockSha256']
        if not replay:
            if current_lock != meta['baseLockSha256']:
                raise ValueError('Delta dependency base version mismatch; import the base version or use a full bundle')
            previous_bundle = current / MARKER / 'manifest.json'
            previous_identity = (json.loads(previous_bundle.read_text()).get('originalArtifactSha256')
                                 if previous_bundle.is_file() else current_archive)
            if previous_identity != meta.get('baseArtifactSha256'):
                raise ValueError('Delta dependency base artifact mismatch; choose the exact deployed version')
    files = wheel_entries(meta)
    selected = []
    missing = []
    for f in files:
        name, sha = f['name'], f['sha256']
        resource = bundle / 'wheels' / name if f['included'] else bank / sha / name
        if f['included'] and embedded_sizes is not None:
            available = embedded_sizes.get(name) == f['size']
        else:
            no_links(resource)
            available = resource.is_file() and resource.stat().st_size == f['size'] and digest(resource) == sha
            if not available and not f['included'] and not resource.exists() and repository is not None:
                resource = repository_file(repository, sha, name)
                no_links(resource)
                available = resource.is_file() and resource.stat().st_size == f['size'] and digest(resource) == sha
        if available:
            selected.append((f, resource))
        else:
            missing.append(name)
    if missing:
        for name in missing:
            print('WHEEL_MISSING: ' + name, flush=True)
        raise ValueError('Dependency missing or checksum mismatch: ' + ', '.join(missing)
                         + '; add matching wheels to the target repository or use a full bundle')
    included = set(embedded_sizes) if embedded_sizes is not None else embedded_wheel_names(bundle / 'wheels')
    if included != {f['name'] for f in files if f['included']}:
        raise ValueError('Undeclared dependency resource')
    if embedded_sizes is not None:
        return [f['name'] for f, _ in selected]
    if validate_only:
        return selected
    resolved = links or code.parent / 'dependency-links'
    no_links(resolved)
    for f, _ in selected:
        destination = bank / f['sha256'] / f['name']
        no_links(destination)
        if destination.exists() and (not destination.is_file() or destination.stat().st_size != f['size'] or digest(destination) != f['sha256']):
            raise ValueError('Existing dependency resource is corrupt; repair the wheel store')
    resolved.mkdir(parents=True, exist_ok=True)
    for f, resource in selected:
        destination = bank / f['sha256'] / f['name']
        if not destination.exists():
            destination.parent.mkdir(parents=True, exist_ok=True)
            temporary = destination.with_suffix('.tmp-' + str(os.getpid()))
            no_links(destination)
            output = temporary.open('xb')
            try:
                with output, resource.open('rb') as src:
                    shutil.copyfileobj(src, output)
                if digest(temporary) != f['sha256']:
                    raise ValueError('Dependency resource changed during preparation: ' + f['name'])
                os.replace(temporary, destination)
            finally:
                temporary.unlink(missing_ok=True)
        if destination.stat().st_size != f['size'] or digest(destination) != f['sha256']:
            raise ValueError('Existing dependency resource is corrupt; repair the wheel store')
        no_links(resolved / f['name'])
        stage_install_file(destination, resolved / f['name'], f['sha256'])
    return resolved


def active_pins(text):
    from pip._vendor.packaging.requirements import Requirement

    for line in re.sub(r'\\\r?\n[ \t]*', ' ', text).splitlines():
        if not line.strip() or line.lstrip().startswith(('#', '--')):
            continue
        requirement = Requirement(line.split(' --hash=')[0])
        if requirement.marker is None or requirement.marker.evaluate():
            yield line, requirement, set(re.findall(r'--hash=sha256:([a-f0-9]{64})', line))


def preflight_bundle(source, root, expected_mode, work, repository_wheels=None, repository=None):
    from pip._vendor.packaging.tags import sys_tags
    from pip._vendor.packaging.utils import canonicalize_name, parse_wheel_filename

    metadata = {}
    target = work / 'metadata'
    code = unpack(source, target, dependency_metadata=metadata, extract_wheels=repository_wheels is not None)
    wheel_dir = (code / MARKER / 'wheels').relative_to(target).as_posix()
    sizes = {path.name: size for path, size in metadata.items() if path.parent.as_posix() == wheel_dir}
    archive_sha256 = digest(source)
    if repository_wheels is None:
        names = prepare_bundle(code, root, archive_sha256, expected_mode=expected_mode,
                               embedded_sizes=sizes, repository=repository)
    else:
        verified = prepare_bundle(code, root, archive_sha256, expected_mode=expected_mode,
                                  validate_only=True, repository=repository)
        names = [entry['name'] for entry, _ in verified] if verified is not None else None
    if names is None:
        raise ValueError('Declared dependency bundle manifest is missing')
    supported = set(sys_tags())
    versions = {}
    for file in names:
        name, version, _, tags = parse_wheel_filename(file)
        if supported.intersection(tags):
            versions.setdefault(name, []).append(version)
    export = work / 'pinned.txt'
    pins = list(active_pins(requirements(code, export, offline=True)))
    missing = [req.name + str(req.specifier) for _, req, _ in pins
               if not any(version in req.specifier for version in versions.get(canonicalize_name(req.name), ()))]
    for pin in missing:
        print('WHEEL_MISSING: ' + pin, flush=True)
    if missing:
        raise ValueError('The dependency bundle does not cover the lock for the selected image')
    if repository_wheels is not None:
        stage_bundle_repository_wheels(verified, pins, supported, repository_wheels)
    print('DEPENDENCY_PREFLIGHT_PASS', flush=True)


def stage_bundle_repository_wheels(verified, pins, supported, destination):
    from pip._vendor.packaging.utils import canonicalize_name, parse_wheel_filename

    destination.mkdir()
    for entry, wheel in verified:
        name, version, _, tags = parse_wheel_filename(entry['name'])
        sha = entry['sha256']
        if (entry['size'] <= 500 * 1024 ** 2 and supported.intersection(tags)
                and any(name == canonicalize_name(req.name) and version in req.specifier and sha in hashes
                        for _, req, hashes in pins)):
            stage_locked_wheel(wheel, destination, sha, [], 'COLLECTED', '')
        else:
            print('WHEEL_REPOSITORY_SKIPPED: ' + entry['name'], flush=True)


def preflight_legacy(source, work, offline):
    code = unpack(source, work / 'resolver', allow_requirements=True)
    uv = '/usr/local/bin/uv'
    with tempfile.TemporaryDirectory(prefix='shipyard-resolver-') as directory:
        target = Path(directory)
        env = dict(os.environ, UV_PROJECT_ENVIRONMENT=str(target / 'venv'), UV_NO_PROGRESS='true', NO_COLOR='1')
        if (code / 'pyproject.toml').is_file():
            command = [uv, 'sync', '--dry-run', '--locked', '--no-dev', '--no-install-project',
                       '--python', '/usr/local/bin/python3', '--project', code]
        else:
            command = [uv, 'pip', 'sync', '--dry-run', '--find-links', '/wheel-resources',
                       '--target', target / 'packages', '--python', '/usr/local/bin/python3', code / 'requirements.txt']
            if offline:
                command.append('--no-index')
        if offline:
            command.append('--offline')
        result = subprocess.run([str(arg) for arg in command], cwd=code, env=env, stdout=subprocess.PIPE,
                                stderr=subprocess.STDOUT, text=True, errors='replace')
    print(result.stdout, end='', flush=True)
    if result.returncode:
        error = ' '.join(line.strip(' │╰─▶×') for line in result.stdout.splitlines()
                         if line.startswith(('  ╰', '      ', 'error:', '  ×')))
        print('DEPENDENCY_RESOLUTION_FAILED: ' + error[:600], flush=True)
        raise SystemExit(result.returncode)
    print('DEPENDENCY_PREFLIGHT_PASS', flush=True)


class LockedWheelMissing(ValueError):
    pass


def select_repository_wheels(pins, repository, wheelhouse, *, legacy=False):
    """Resolve compatible locked wheels using the repository alone."""
    from pip._vendor.packaging.tags import sys_tags
    from pip._vendor.packaging.utils import canonicalize_name, parse_wheel_filename

    no_links(repository)
    pins = list(pins)
    required = {sha for _, _, hashes in pins for sha in hashes}
    provenance = repository_wheel_provenance(repository, None if legacy else required)
    tags = {tag: rank for rank, tag in enumerate(sys_tags())}
    candidates = {}
    variants = repository / '.variants'
    no_links(variants)
    wheels = list(repository.glob('*.whl'))
    for directory in variants.iterdir() if variants.is_dir() else ():
        if not directory.is_symlink() and re.fullmatch('[a-f0-9]{64}', directory.name):
            wheels.extend(directory.glob('*.whl'))
    for wheel in sorted(wheels):
        if wheel.is_symlink() or not wheel.is_file():
            continue
        try:
            name, version, _, wheel_tags = parse_wheel_filename(wheel.name)
        except ValueError:
            continue
        rank = min((tags[tag] for tag in wheel_tags if tag in tags), default=len(tags))
        candidates.setdefault(name, []).append((rank, wheel.name, version, wheel))

    selected, missing = [], []
    for line, requirement, hashes in pins:
        versions = sorted(entry for entry in candidates.get(canonicalize_name(requirement.name), ())
                          if entry[2] in requirement.specifier)
        compatible = [entry for entry in versions if entry[0] < len(tags)]
        # Exact lock bytes take precedence over a recovered or locally built equivalent.
        compatible.sort(key=lambda row: row[3] in provenance)
        for _, _, _, wheel in compatible:
            sha = digest(wheel)
            original = provenance.get(wheel)
            if original and sha != original['sha256']:
                raise ValueError('Migrated cache wheel has changed: ' + wheel.name)
            if (legacy and not hashes and wheel.parent == repository and not original) or sha in hashes or (
                    original and hashes.intersection(original['sourceHashes'])):
                origin = original['origin'] if original else 'COLLECTED'
                source_hashes = original['sourceHashes'] if original else []
                selected.append(stage_locked_wheel(wheel, wheelhouse, sha, source_hashes, origin, line))
                break
        else:
            reason = ('摘要不匹配' if compatible else '平台标签不兼容' if versions else '仓库缺少 Wheel')
            missing.append((line, requirement, hashes, reason))
    return selected, missing


def stage_install_file(wheel, target, sha):
    # uv validates local file freshness by path and mtime. A fresh per-release
    # copy must keep both stable for the same verified bytes, including FULL.
    shutil.copyfile(wheel, target)
    stamp = 946684800 + int(sha[:8], 16) % 700000000
    os.utime(target, (stamp, stamp))


def stage_locked_wheel(wheel, wheelhouse, sha, source_hashes, origin, pin):
    target = wheelhouse / wheel.name
    if not target.exists():
        stage_install_file(wheel, target, sha)
    if digest(target) != sha:
        raise ValueError('Wheel file changed or conflicts with the selected wheel: ' + wheel.name)
    return {'fileName': wheel.name, 'sha256': sha, 'sourceHashes': source_hashes,
            'origin': origin, 'pin': pin}


def local_source_pins(missing, repository):
    from pip._vendor.packaging.utils import canonicalize_name, parse_sdist_filename
    sources = {}
    for file in repository.iterdir() if repository.is_dir() else ():
        if file.is_symlink() or not file.is_file() or not file.name.endswith(('.tar.gz', '.zip')):
            continue
        try:
            name, version = parse_sdist_filename(file.name)
        except ValueError:
            continue
        sources.setdefault(name, []).append((version, file))
    for line, req, hashes, reason in missing:
        for version, file in sources.get(canonicalize_name(req.name), ()):
            if version in req.specifier and digest(file) in hashes:
                yield line, req, hashes, file
                break


def build_local_sources(missing, repository, wheelhouse, *, receipts=False):
    selected = []
    for line, req, hashes, source in local_source_pins(missing, repository):
        # Use an explicit, verified input. Build isolation may only read local build dependencies.
        try:
            selected.extend(download_missing_wheels([(line, req, hashes)], [], repository, wheelhouse,
                            write_receipts=receipts, source=source))
        except LockedWheelMissing:
            print('WHEEL_BUILD_MISSING: ' + source.name, flush=True)
    complete = {entry['pin'] for entry in selected}
    return selected, [row for row in missing if row[0] not in complete]


def download_missing_wheels(pins, index_options, repository, wheelhouse, *, write_receipts=False, source=None, legacy=False):
    """Fetch only missing pins and capture the verified source digest for built wheels."""
    from pip._vendor.packaging.tags import sys_tags
    from pip._vendor.packaging.utils import canonicalize_name, parse_wheel_filename

    selected = []
    supported = set(sys_tags())
    for line, requirement, hashes in pins:
        try:
            with tempfile.TemporaryDirectory(prefix='distribution-', dir=wheelhouse.parent) as directory:
                temporary = Path(directory)
                pin = temporary / 'pin.txt'
                pin.write_text('\n'.join([*index_options, line]) + '\n')
                built = {}
                if source is not None:
                    locked = digest(source)
                    if locked not in hashes:
                        raise ValueError('Local source changed: ' + source.name)
                    pin.write_text(source.resolve().as_uri() + ' --hash=sha256:' + locked + '\n')
                if legacy and not hashes:
                    subprocess.run([sys.executable, '-m', 'pip', 'download', '--disable-pip-version-check',
                                    '--no-cache-dir', '--no-deps', '--only-binary=:all:', '-d',
                                    str(temporary / 'wheels'), str(requirement)], check=True)
                else:
                    collect_wheels(pin, temporary / 'wheels', resources=repository, built_sources=built,
                                   offline=source is not None)
                wheels = list((temporary / 'wheels').glob('*.whl'))
                if len(wheels) != 1:
                    raise ValueError('Expected one wheel for ' + str(requirement))
                wheel = wheels[0]
                name, version, _, tags = parse_wheel_filename(wheel.name)
                sha = digest(wheel)
                source_hashes = built.get(wheel.name, [])
                if (name != canonicalize_name(requirement.name) or version not in requirement.specifier
                        or not supported.intersection(tags)
                        or (not (legacy and not hashes) and not hashes.intersection(source_hashes or [sha]))):
                    raise ValueError('Wheel failed lock or compatibility check: ' + wheel.name)
                origin = 'BUILT' if source_hashes else 'COLLECTED'
                selected.append(stage_locked_wheel(wheel, wheelhouse, sha, source_hashes, origin, line))
                if write_receipts:
                    # Publish a receipt only after this locked distribution is complete.
                    receipts = wheelhouse.with_name(wheelhouse.name + '-receipts')
                    receipts.mkdir(exist_ok=True)
                    pending = receipts / (sha + '.tmp')
                    receipt = {key: value for key, value in selected[-1].items() if key != 'pin'}
                    pending.write_text(json.dumps(receipt), encoding='utf-8')
                    pending.replace(receipts / (sha + '.json'))
        except subprocess.CalledProcessError as error:
            raise LockedWheelMissing('未能补齐锁定的 Wheel：' + requirement.name + str(requirement.specifier)) from error
    return selected


def report_missing_wheels(missing):
    for _, requirement, _, reason in missing:
        print('WHEEL_MISSING: ' + requirement.name + str(requirement.specifier) + ' (' + reason + ')', flush=True)


def export_repository_wheels(pinned, wheelhouse, offline, repository=Path('/wheel-resources')):
    """Use repository bytes and return only newly fetched wheels for repository admission."""
    wheelhouse.mkdir()
    text = pinned.read_text()
    _, missing = select_repository_wheels(list(active_pins(text)), repository, wheelhouse)
    if not missing:
        return
    supplements, missing = build_local_sources(missing, repository, wheelhouse, receipts=True)
    report_missing_wheels(missing)
    if offline and missing:
        _, req, _, reason = missing[-1]
        raise LockedWheelMissing(f'离线依赖收集失败，共 {len(missing)} 项，最后一项 {req.name}{req.specifier}（{reason}）')
    index_options = [line for line in text.splitlines() if line.startswith(('--index-url ', '--extra-index-url '))]
    if missing:
        supplements.extend(download_missing_wheels(
            [row[:3] for row in missing], index_options, repository, wheelhouse, write_receipts=True))
    collected = wheelhouse.with_name(wheelhouse.name + '-distributions')
    collected.mkdir()
    provenance = []
    for entry in supplements:
        shutil.copyfile(wheelhouse / entry['fileName'], collected / entry['fileName'])
        if entry['sourceHashes']:
            provenance.append({key: value for key, value in entry.items() if key != 'pin'})
    if provenance:
        path = wheelhouse.with_name(wheelhouse.name + '-wheel-provenance.json')
        path.write_text(json.dumps(provenance), encoding='utf-8')


def write_selected_requirements(pinned, selected):
    lines = []
    for entry in selected:
        pin = re.sub(r' --hash=sha256:[a-f0-9]{64}', '', entry['pin']).rstrip()
        lines.append(pin + ' --hash=sha256:' + entry['sha256'])
    pinned.write_text('\n'.join(dict.fromkeys(lines)) + '\n', encoding='utf-8')


def legacy_registry_pins(path):
    """Accept exact registry pins only. Delegate includes, URLs and ranges to the legacy resolver."""
    from pip._vendor.packaging.requirements import Requirement, InvalidRequirement

    lines = []
    for raw in re.sub(r'\\\r?\n[ \t]*', ' ', path.read_text(encoding='utf-8-sig')).splitlines():
        line = raw.split('#', 1)[0].strip()
        if not line:
            continue
        if not re.fullmatch(r'[A-Za-z0-9_.-]+==[A-Za-z0-9_.!+-]+(?: --hash=sha256:[0-9a-f]{64})*', line):
            return None
        try:
            Requirement(line.split(' ', 1)[0])
        except InvalidRequirement:
            return None
        lines.append(line)
    return '\n'.join(lines)


def managed_wheels(online, image_id):
    work = Path('/work')
    repository = Path('/wheel-resources')
    snapshot = work / 'install'
    wheelhouse = snapshot / 'wheels'
    manifest = snapshot / 'managed-wheels.json'
    pending = work / 'pending-wheels.json'
    source = Path('/incoming.tar')
    if not online:
        code = unpack(source, work / 'code', allow_requirements=True, dependency_metadata={})
        identity = {'archiveSha256': digest(source), 'imageId': image_id}
        snapshot.mkdir()
        def use_existing_install(reason, *, resolve=False):
            manifest.write_text(json.dumps({**identity, 'legacy': True}), encoding='utf-8')
            if resolve:
                (work / 'legacy-resolver').touch()
            print('WHEEL_COLLECTION: using existing install path for ' + reason, flush=True)
            return True

        if (code / MARKER).exists():
            (work / 'portable-preflight').touch()
            return use_existing_install('embedded dependency bundle')
        legacy = not (code / 'pyproject.toml').is_file()
        if legacy:
            text = legacy_registry_pins(code / 'requirements.txt')
            if text is None:
                return use_existing_install('complex requirements.txt project', resolve=True)
        else:
            try:
                text = requirements(code, work / 'locked-requirements.txt', offline=True)
            except NonRegistryRequirements:
                return use_existing_install('non-registry dependencies', resolve=True)
        index_options = [line for line in text.splitlines() if line.startswith(('--index-url ', '--extra-index-url '))]
        wheelhouse.mkdir()
        selected, missing = select_repository_wheels(list(active_pins(text)), repository, wheelhouse, legacy=legacy)
        if missing:
            built, missing = build_local_sources(missing, repository, wheelhouse)
            selected.extend(built)
        if missing:
            report_missing_wheels(missing)
            pending.write_text(json.dumps({'identity': identity, 'indexes': index_options, 'files': selected, 'legacyPins': legacy,
                                           'missing': [row[0] for row in missing]}), encoding='utf-8')
            return False
    else:
        previous = json.loads(pending.read_text())
        identity, index_options, selected = (previous[key] for key in ('identity', 'indexes', 'files'))
        if identity != {'archiveSha256': digest(source), 'imageId': image_id}:
            raise ValueError('Wheel collection input changed')
        pins = list(active_pins('\n'.join(previous['missing'])))
        legacy = previous.get('legacyPins', False)
        found, missing = select_repository_wheels(pins, repository, wheelhouse, legacy=legacy)
        selected.extend(found)
        selected.extend(download_missing_wheels([row[:3] for row in missing], index_options, repository,
                                                wheelhouse, legacy=legacy))
    write_selected_requirements(snapshot / 'wheel-requirements.txt', selected)
    files = {}
    for entry in selected:
        files[entry['fileName']] = {key: value for key, value in entry.items() if key != 'pin'}
    manifest.write_text(json.dumps({**identity, 'files': list(files.values())}), encoding='utf-8')
    print(f'WHEEL_SET_READY={len(selected)}', flush=True)
    return True


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--mode', choices=('NONE','FULL','DELTA','MANAGED','PREFLIGHT','LEGACY'), required=True)
    parser.add_argument('--image-id', required=True)
    parser.add_argument('--offline', action='store_true')
    parser.add_argument('--expected-mode', choices=('FULL','DELTA'))
    parser.add_argument('--repository-wheel-output', type=Path)
    parser.add_argument('--repository-wheel-input', type=Path)
    args = parser.parse_args()
    if args.mode == 'PREFLIGHT':
        try:
            with tempfile.TemporaryDirectory(prefix='shipyard-dependency-preflight-') as directory:
                preflight_bundle(Path('/incoming.tar'), Path('/project-runtime'), args.expected_mode, Path(directory),
                                 args.repository_wheel_output, args.repository_wheel_input)
        except (OSError, ValueError, subprocess.CalledProcessError) as error:
            parser.exit(2, 'ERROR: ' + str(error) + '\n')
        sys.exit(0)
    if args.mode == 'LEGACY':
        preflight_legacy(Path('/incoming.tar'), Path('/work'), args.offline)
        sys.exit(0)
    try:
        if args.mode == 'MANAGED':
            sys.exit(0 if managed_wheels(not args.offline, args.image_id) else 3)
        build(args)
    except (OSError, ValueError) as error:
        parser.exit(2, 'ERROR: ' + str(error) + '\n')
