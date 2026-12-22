"""Regression checks for locked source builds and portable wheel integrity."""
# @author xiesong
# @date 2026-11-19
# @description 验证源码发行包构建、离线来源限制及构建后 wheel 的哈希与 marker
import importlib.util
import hashlib
import json
import random
import shutil
import tarfile
from types import SimpleNamespace
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import zipfile

HELPER = Path(__file__).parents[1] / 'main/resources/runtime/dependency-bundle.py'
spec = importlib.util.spec_from_file_location('dependency_bundle', HELPER)
bundle = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bundle)


class DependencyBundleTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def wheel(self, directory, name='source_package', version='0.3.6'):
        directory.mkdir(exist_ok=True)
        wheel = directory / f'{name}-{version}-py3-none-any.whl'
        with zipfile.ZipFile(wheel, 'w') as archive:
            archive.writestr(f'{name}-{version}.dist-info/METADATA', f'Name: {name}\nVersion: {version}\n')
        return wheel

    def test_legacy_pins_select_compatible_wheels_without_relaxing_lock_policy(self):
        req = self.root / 'requirements.txt'
        req.write_text('source-package==0.3.6\n')
        repo, stage = self.root / 'repo', self.root / 'stage'
        stage.mkdir()
        wheel = self.wheel(repo)
        pins = list(bundle.active_pins(bundle.legacy_registry_pins(req)))
        self.assertTrue(bundle.select_repository_wheels(pins, repo, stage)[1])
        selected, missing = bundle.select_repository_wheels(pins, repo, stage, legacy=True)
        self.assertFalse(missing)
        self.assertEqual(bundle.digest(wheel), selected[0]['sha256'])
        req.write_text('-r extra.txt\n')
        self.assertIsNone(bundle.legacy_registry_pins(req))

    def test_offline_source_build_is_locked_and_recorded_before_export(self):
        repo = self.root / 'repo'
        repo.mkdir()
        source = repo / 'source_package-0.3.6.tar.gz'
        source.write_bytes(b'local source')
        sha = bundle.digest(source)
        pin = self.root / 'requirements.txt'
        pin.write_text('source-package==0.3.6 --hash=sha256:' + sha)
        def collect(pinned, wheels, **kwargs):
            self.assertTrue(kwargs['offline'])
            self.assertIn(source.as_uri(), pinned.read_text())
            wheel = self.wheel(wheels)
            kwargs['built_sources'][wheel.name] = [sha]
        with patch.object(bundle, 'collect_wheels', side_effect=collect):
            bundle.export_repository_wheels(pin, self.root / 'downloaded', True, repo)
        provenance = json.loads((self.root / 'downloaded-wheel-provenance.json').read_text())
        self.assertEqual([sha], provenance[0]['sourceHashes'])
        source.write_bytes(b'changed')
        with self.assertRaises(bundle.LockedWheelMissing):
            bundle.export_repository_wheels(pin, self.root / 'other', True, repo)

    def test_locked_wheel_receipt_survives_next_download_failure(self):
        from pip._vendor.packaging.requirements import Requirement
        source = self.wheel(self.root / 'source')
        sha = bundle.digest(source)
        target = self.root / 'downloaded'
        target.mkdir()
        def collect(pin, wheels, **kwargs):
            if 'missing' in pin.read_text():
                raise bundle.subprocess.CalledProcessError(1, 'pip')
            wheels.mkdir()
            shutil.copyfile(source, wheels / source.name)
        pins = [(name, Requirement(name), {sha}) for name in ('source-package==0.3.6', 'missing==1')]
        with patch.object(bundle, 'collect_wheels', side_effect=collect), self.assertRaises(bundle.LockedWheelMissing):
            bundle.download_missing_wheels(pins, [], self.root, target, write_receipts=True)
        receipt = self.root / 'downloaded-receipts' / (sha + '.json')
        self.assertEqual(json.loads(receipt.read_text()), {
            'fileName': source.name, 'sha256': sha, 'origin': 'COLLECTED', 'sourceHashes': []})

    def test_adds_built_hash_only_to_matching_pin_and_retains_markers(self):
        wheels = self.root / 'wheels'
        wheel = self.wheel(wheels)
        pinned = self.root / 'requirements.txt'
        original = 'a' * 64
        pinned.write_text('--index-url https://example.invalid/simple\nsource-package==0.3.6 ; python_version >= "3.11" \\\n    --hash=sha256:' + original + '\nsource-package==1.0 ; python_version < "3.11" \\\n    --hash=sha256:' + original + '\n')
        bundle.add_wheel_hashes(pinned, wheels)
        lines = pinned.read_text().splitlines()
        self.assertEqual('--index-url https://example.invalid/simple', lines[0])
        self.assertIn('python_version >= "3.11"', lines[1])
        self.assertIn('--hash=sha256:' + original, lines[1])
        self.assertIn('--hash=sha256:' + bundle.digest(wheel), lines[1])
        self.assertNotIn(bundle.digest(wheel), lines[2])

    def test_verifies_sources_before_building_and_reports_built_hashes(self):
        pinned = self.root / 'requirements.txt'
        pinned.write_text('--index-url https://example.invalid/simple\nsource-package==0.3.6 --hash=sha256:' + 'a' * 64)
        commands = []
        def run(command, **kwargs):
            commands.append(command)
            if 'download' in command:
                downloaded = Path(command[command.index('-d') + 1])
                (downloaded / 'source-package-0.3.6.tar.gz').write_bytes(b'verified-source')
            else:
                self.wheel(Path(command[command.index('--wheel-dir') + 1]))
        destination = self.root / 'wheels'
        with patch.object(bundle.subprocess, 'run', side_effect=run):
            built = bundle.collect_wheels(pinned, destination, offline=True)
        self.assertIn('--require-hashes', commands[0])
        self.assertNotIn('--only-binary=:all:', commands[0])
        self.assertIn('--no-deps', commands[1])
        for command in commands:
            self.assertIn('--no-index', command)
            self.assertEqual('/wheel-resources', command[command.index('--find-links') + 1])
        self.assertIn('https://example.invalid/simple', commands[1])
        self.assertEqual({bundle.digest(next(destination.iterdir()))}, built)

    def test_upstream_wheels_are_copied_without_rebuilding(self):
        pinned = self.root / 'requirements.txt'
        pinned.write_text('source-package==0.3.6')
        def run(command, **kwargs):
            self.wheel(Path(command[command.index('-d') + 1]))
        with patch.object(bundle.subprocess, 'run', side_effect=run) as run_mock:
            built = bundle.collect_wheels(pinned, self.root / 'wheels')
        self.assertEqual(set(), built)
        self.assertEqual(1, run_mock.call_count)

    def test_download_hash_failure_stops_before_build(self):
        pinned = self.root / 'requirements.txt'
        pinned.write_text('source-package==0.3.6')
        error = bundle.subprocess.CalledProcessError(1, 'pip download')
        with patch.object(bundle.subprocess, 'run', side_effect=error) as run_mock:
            with self.assertRaises(bundle.subprocess.CalledProcessError):
                bundle.collect_wheels(pinned, self.root / 'wheels')
        self.assertEqual(1, run_mock.call_count)

    def raw_release(self, version, lock):
        code = self.root / version
        code.mkdir()
        (code / 'pyproject.toml').write_text('[project]\nname = "demo"\nversion = "1.0"\n')
        (code / 'uv.lock').write_text(lock)
        (code / 'app.py').write_text(f'version = {version!r}\n')
        artifact = self.root / f'{version}.tar'
        with tarfile.open(artifact, 'w') as tar:
            for file in code.iterdir():
                tar.add(file, arcname=file.name)
        release = self.root / f'{version}.zip'
        manifest = {'code': 'demo', 'releaseVersion': version, 'artifacts': [
            {'name': 'app.tar', 'entry': 'artifacts/app.tar', 'sha256': bundle.digest(artifact)}]}
        with zipfile.ZipFile(release, 'w', compression=zipfile.ZIP_DEFLATED) as archive:
            archive.writestr('manifest.json', json.dumps(manifest))
            archive.write(artifact, 'artifacts/app.tar')
        return release

    def export_release(self, work, target, mode, collect, base=None):
        work.mkdir()
        shutil.copyfile(target, work / 'target.zip')
        if base is not None:
            shutil.copyfile(base, work / 'base.zip')

        def export_requirements(code, output, *, offline):
            self.assertTrue(offline)
            shutil.copyfile(code / 'uv.lock', output)

        with (patch.object(bundle, 'Path', side_effect=lambda path: work if path == '/work' else Path(path)),
              patch.object(bundle, 'requirements', side_effect=export_requirements),
              patch.object(bundle, 'export_repository_wheels', side_effect=collect)):
            bundle.build(SimpleNamespace(mode=mode, offline=True, image_id='test-image'))
        return work / 'result.zip'

    def test_unchanged_rebuilt_dependency_is_reused_and_empty_wheel_tar_installs_from_base(self):
        wheel_name = 'rebuilt-1-py3-none-any.whl'
        payload = random.Random(15).randbytes(256 * 1024)

        def collect(_pin, destination, _offline):
            destination.mkdir()
            wheel = destination / wheel_name
            wheel.write_bytes(payload)
            return {bundle.digest(wheel)}

        base = self.export_release(self.root / 'full-base', self.raw_release('v1', 'same lock'), 'FULL', collect)
        current = self.raw_release('v2', 'same lock')
        full = self.export_release(self.root / 'full-v2', current, 'FULL', collect)

        def unexpected_collection(*_args):
            self.fail('Unchanged requirements must not rebuild or collect base wheels')

        delta = self.export_release(self.root / 'delta-v2', current, 'DELTA', unexpected_collection, base)
        self.assertLess(delta.stat().st_size, full.stat().st_size / 10)
        workspace = self.root / 'workspace'
        workspace.mkdir()
        _, _, base_code = bundle.read_release(base, workspace)
        bundle.prepare_bundle(base_code, workspace)
        incoming = self.root / 'incoming'
        incoming.mkdir()
        manifest, _, incoming_code = bundle.read_release(delta, incoming)
        self.assertEqual(0, manifest['dependencies']['includedCount'])
        self.assertEqual(1, manifest['dependencies']['fileCount'])
        self.assertTrue((incoming_code / bundle.MARKER / 'wheels').is_dir())
        self.assertEqual("version = 'v2'\n", (incoming_code / 'app.py').read_text())
        resolved = bundle.prepare_bundle(incoming_code, workspace)
        self.assertEqual(payload, (resolved / wheel_name).read_bytes())

    def test_changed_lock_compares_exact_wheel_identity_to_portable_base_inventory(self):
        reused = 'rebuilt-1-py3-none-any.whl'
        changed = 'changed-1-py3-none-any.whl'
        removed = 'removed-1-py3-none-any.whl'

        def collect(pin, destination, _offline):
            destination.mkdir()
            is_base = pin.read_text() == 'old lock'
            (destination / reused).write_bytes(b'exact rebuilt bytes')
            (destination / changed).write_bytes(b'old' if is_base else b'new')
            if is_base:
                (destination / removed).write_bytes(b'removed distribution')
            return {bundle.digest(destination / reused)}

        base = self.export_release(self.root / 'full-base', self.raw_release('v1', 'old lock'), 'FULL', collect)
        target = self.raw_release('v2', 'new lock')
        delta = self.export_release(self.root / 'delta-v2', target, 'DELTA', collect, base)
        inspected = self.root / 'inspected'
        inspected.mkdir()
        _, _, code = bundle.read_release(delta, inspected)
        deps = code / bundle.MARKER
        meta = json.loads((deps / 'manifest.json').read_text())
        self.assertEqual({changed: True, reused: False}, {f['name']: f['included'] for f in meta['files']})
        self.assertEqual({changed}, {wheel.name for wheel in (deps / 'wheels').iterdir()})

    def test_plain_delta_base_reuses_only_unchanged_locked_wheels_from_shared_repository(self):
        reused = 'demo-1-py3-none-any.whl'
        updated = 'extra-2-py3-none-any.whl'
        payload = random.Random(15).randbytes(256 * 1024)
        pinned = f'demo==1 --hash=sha256:{hashlib.sha256(payload).hexdigest()}\n'
        previous = b'previous bytes'
        changed = b'updated wheel'

        def collect(_pinned, destination, _offline):
            destination.mkdir()
            (destination / reused).write_bytes(payload)
            (destination / updated).write_bytes(changed)

        base = self.raw_release('v1', pinned + f'extra==1 --hash=sha256:{hashlib.sha256(previous).hexdigest()}\n')
        target = self.raw_release('v2', pinned + f'extra==2 --hash=sha256:{hashlib.sha256(changed).hexdigest()}\n')
        full = self.export_release(self.root / 'full', target, 'FULL', collect)
        delta = self.export_release(self.root / 'delta', target, 'DELTA', collect, base)
        self.assertLess(delta.stat().st_size, full.stat().st_size / 10)
        inspected = self.root / 'inspected'
        inspected.mkdir()
        manifest, _, code = bundle.read_release(delta, inspected)
        self.assertEqual(1, manifest['dependencies']['includedCount'])
        self.assertEqual([updated], [wheel.name for wheel in (code / bundle.MARKER / 'wheels').iterdir()])

        workspace = self.root / 'workspace'
        workspace.mkdir()
        _, base_artifact, base_code = bundle.read_release(base, workspace)
        depot = self.root / 'shared'
        depot.mkdir()
        with self.assertRaisesRegex(ValueError, 'base artifact mismatch'):
            (base_code / '.shipyard-runtime-receipt.json').write_text(json.dumps({'archive_sha256': 'wrong'}))
            bundle.prepare_bundle(code, workspace, repository=depot)
        (base_code / '.shipyard-runtime-receipt.json').write_text(json.dumps({'archive_sha256': base_artifact['sha256']}))
        (depot / reused).write_bytes(b'x' * len(payload))
        with self.assertRaisesRegex(ValueError, 'checksum mismatch'):
            bundle.prepare_bundle(code, workspace, repository=depot)
        (depot / reused).write_bytes(payload)
        verified = bundle.prepare_bundle(code, workspace, validate_only=True, repository=depot)
        self.assertEqual(depot / reused, next(path for entry, path in verified if entry['name'] == reused))
        self.assertFalse((workspace / '.runtime').exists())
        resolved = bundle.prepare_bundle(code, workspace, repository=depot)
        self.assertEqual(payload, (resolved / reused).read_bytes())
        (depot / reused).unlink()
        self.assertEqual(resolved, bundle.prepare_bundle(code, workspace))

    def test_replaying_same_delta_archive_accepts_target_receipt_but_checks_cached_wheels(self):
        workspace = self.root / 'workspace'
        current = workspace / 'code'
        current.mkdir(parents=True)
        (current / 'uv.lock').write_text('target lock')
        archive_hash = 'a' * 64
        (current / '.shipyard-runtime-receipt.json').write_text(json.dumps({'archive_sha256': archive_hash}))
        incoming = self.root / 'incoming'
        (incoming / bundle.MARKER).mkdir(parents=True)
        (incoming / 'uv.lock').write_text('target lock')
        wheel_hash = hashlib.sha256(b'wheel').hexdigest()
        wheel_name = 'demo-1-py3-none-any.whl'
        metadata = {
            'format': 'shipyard-python-dependencies', 'version': 1, 'mode': 'DELTA',
            'runtime': bundle.runtime_identity(), 'lockSha256': bundle.digest(incoming / 'uv.lock'),
            'baseLockSha256': 'c' * 64, 'baseArtifactSha256': 'd' * 64,
            'files': [{'name': wheel_name, 'sha256': wheel_hash, 'size': 5, 'included': False}],
        }
        (incoming / bundle.MARKER / 'manifest.json').write_text(json.dumps(metadata))
        with self.assertRaisesRegex(ValueError, 'base version mismatch'):
            bundle.prepare_bundle(incoming, workspace, 'e' * 64)
        with self.assertRaisesRegex(ValueError, 'Dependency missing or checksum mismatch'):
            bundle.prepare_bundle(incoming, workspace, archive_hash)
        cache = workspace / '.runtime' / 'dependency-wheels' / wheel_hash
        cache.mkdir(parents=True)
        (cache / wheel_name).write_bytes(b'wheel')
        resolved = bundle.prepare_bundle(incoming, workspace, archive_hash)
        self.assertEqual((resolved / wheel_name).read_bytes(), b'wheel')


if __name__ == '__main__':
    unittest.main()
