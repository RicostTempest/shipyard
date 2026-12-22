# @author xiesong
# @date 2026-11-19
# @description 校验旧缓存转换、损坏隔离、幂等及来源摘要与锁文件的严格关联
import base64
import csv
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import tempfile
import unittest
from pip._vendor import msgpack

RUNTIME = Path(__file__).resolve().parents[1] / 'main/resources/runtime'
def load(name):
    spec = importlib.util.spec_from_file_location(name.replace('-', '_'), RUNTIME / (name + '.py'))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module
migration = load('dependency-cache-migrate')
bundle = load('dependency-bundle')

class CacheMigrationTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.cache = self.root / 'cache'
        self.archive = self.cache / 'archive-v0/abcdefgh'
        self.archive.mkdir(parents=True)
        files = {'demo/_vendor/other-1.0.dist-info/METADATA': b'Metadata-Version: 2.1\nName: other\nVersion: 1.0\n', 'demo.py': b'VALUE = 1\n', 'demo-1.0.dist-info/METADATA': b'Metadata-Version: 2.1\nName: demo\nVersion: 1.0\n',
                 'demo-1.0.dist-info/WHEEL': b'Wheel-Version: 1.0\nGenerator: test\nRoot-Is-Purelib: true\nTag: py3-none-any\n'}
        rows = []
        for name, data in files.items():
            file = self.archive / name
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_bytes(data)
            rows.append([name, 'sha256=' + base64.urlsafe_b64encode(hashlib.sha256(data).digest()).decode().rstrip('='), str(len(data))])
        rows.append(['demo-1.0.dist-info/RECORD', '', ''])
        text = io.StringIO(); csv.writer(text, lineterminator='\n').writerows(rows)
        (self.archive / 'demo-1.0.dist-info/RECORD').write_text(text.getvalue())
        self.source = 'a' * 64
        self.reference = self.cache / 'wheels-v7/index/registry/demo/1.0-py3-none-any.http'
        self.reference.parent.mkdir(parents=True)
        self.reference.write_bytes(msgpack.packb(['abcdefgh', [{'Sha256': self.source}], 'demo-1.0-py3-none-any.whl', 0, None]) + b'opaque-http-metadata')
        self.output = self.root / 'packages'

    def test_verified_wheel_is_deterministic_and_cache_is_unchanged(self):
        original = (self.archive / 'demo.py').read_bytes()
        first = migration.migrate(self.cache, self.output)
        second = migration.migrate(self.cache, self.output)
        self.assertEqual(first['entries'], second['entries'])
        self.assertEqual([], first['errors'])
        self.assertEqual([self.source], first['entries'][0]['sourceHashes'])
        self.assertEqual(original, (self.archive / 'demo.py').read_bytes())

    def test_corrupt_cache_payload_is_reported_without_producing_resource(self):
        (self.archive / 'demo.py').write_bytes(b'CORRUPTED')
        result = migration.migrate(self.cache, self.output)
        self.assertEqual([], result['entries'])
        self.assertIn('integrity mismatch', result['errors'][0]['reason'])
        self.assertEqual('demo-1.0-py3-none-any.whl', result['errors'][0]['fileName'])
        self.assertEqual([self.source], result['errors'][0]['sourceHashes'])

    def test_unverified_cache_keeps_platform_for_manual_repair(self):
        name = 'demo-1.0-cp311-cp311-linux_aarch64.whl'
        self.reference.write_bytes(msgpack.packb(['abcdefgh', [], name, 0, None]))
        result = migration.migrate(self.cache, self.output)
        self.assertEqual([], result['entries'])
        self.assertEqual(name, result['errors'][0]['fileName'])
        self.assertEqual(1, result['unreferenced'])
        self.assertEqual([], list(self.output.glob('*.whl')))

    def test_normal_export_ignores_old_cache_and_reuses_migrated_wheel_bytes(self):
        pinned = self.root / 'requirements.txt'
        pinned.write_text('demo==1.0 --hash=sha256:' + self.source + '\n')
        self.output.mkdir()
        with self.assertRaisesRegex(bundle.LockedWheelMissing, 'demo==1.0'):
            bundle.export_repository_wheels(pinned, self.root / 'missing', True, self.output)
        self.assertEqual([], list(self.output.iterdir()))

        entry = migration.migrate(self.cache, self.output)['entries'][0]
        original = self.output / entry['fileName']
        mapping = self.output / '.shipyard-cache'
        mapping.mkdir()
        info = {**entry, 'id': entry['sha256'], 'origin': 'CACHE_REBUILT', 'name': 'demo',
                'version': '1.0', 'size': original.stat().st_size}
        (mapping / (entry['sha256'] + '.json')).write_text(json.dumps(info))
        for attempt in ('first', 'second'):
            destination = self.root / attempt
            bundle.export_repository_wheels(pinned, destination, True, self.output)
            self.assertEqual(original.read_bytes(), (destination / original.name).read_bytes())
            self.assertFalse((self.root / (attempt + '-distributions')).exists())

    def test_export_only_rebuilds_matching_locked_sources_and_skips_hashless_cache(self):
        self.assertEqual([], migration.migrate(self.cache, self.output, locked_hashes={'b' * 64})['entries'])
        self.reference.write_bytes(msgpack.packb(['abcdefgh', [], 'demo-1.0-py3-none-any.whl', 0, None]))
        self.assertEqual([], migration.migrate(self.cache, self.output, locked_hashes={self.source})['entries'])
        self.assertEqual([], list(self.output.iterdir()))

    def test_timestamped_rev_reference_is_supported(self):
        self.reference.unlink()
        self.reference.with_suffix('.rev').write_bytes(msgpack.packb([[1, 2], ['abcdefgh', [{'Sha256': self.source}], 'demo-1.0-py3-none-any.whl', 0, None]]))
        self.assertEqual(1, len(migration.migrate(self.cache, self.output)['entries']))

    def test_rebuilt_hash_requires_matching_locked_source_and_unchanged_wheel(self):
        result = migration.migrate(self.cache, self.output)
        entry = result['entries'][0]
        mapping = self.output / '.shipyard-cache'
        mapping.mkdir()
        info = {**entry, 'id': entry['sha256'], 'origin': 'CACHE_REBUILT', 'name': 'demo', 'version': '1.0', 'size': (self.output / entry['fileName']).stat().st_size}
        (mapping / (entry['sha256'] + '.json')).write_text(json.dumps(info))
        pinned = self.root / 'requirements.txt'
        pinned.write_text('demo==1.0 --hash=sha256:' + 'b' * 64 + '\n')
        self.assertEqual(set(), bundle.add_repository_hashes(pinned, self.output))
        self.assertNotIn(entry['sha256'], pinned.read_text())
        pinned.write_text('demo==1.0 --hash=sha256:' + self.source + '\n')
        self.assertEqual({entry['sha256']}, bundle.add_repository_hashes(pinned, self.output))
        self.assertIn(self.source, pinned.read_text())
        self.assertIn(entry['sha256'], pinned.read_text())
        (self.output / entry['fileName']).write_bytes(b'tampered wheel')
        with self.assertRaisesRegex(ValueError, 'has changed'):
            bundle.add_repository_hashes(pinned, self.output)

if __name__ == '__main__':
    unittest.main()
