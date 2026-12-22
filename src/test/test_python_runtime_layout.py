"""Fixed container paths, generic resource mounts and isolated release environments."""
import argparse
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import shutil
import shlex
import subprocess
import sys
import tarfile
import tempfile
import time
import unittest
from unittest.mock import patch
import uuid
import zipfile

RUNTIME = Path(__file__).resolve().parents[1] / 'main/resources/runtime'
spec = importlib.util.spec_from_file_location('runtime_tools', RUNTIME / 'runtime-tools.py')
runtime = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runtime)
IMAGE = 'pywork/python-runtime:3.11.14-uv0.13.7-bookworm-20261110'


class FixedRuntimeTest(unittest.TestCase):
    def test_run_uses_fixed_root_and_venv_without_a_release_argument(self):
        args = argparse.Namespace(command=['--', 'python', 'main.py', 'all'], port=18200)
        with patch.dict(os.environ, {'PATH': '/usr/bin'}, clear=True), \
                patch.object(sys, 'path', list(sys.path)), \
                patch.object(runtime.os, 'chdir') as chdir, \
                patch.object(runtime.os, 'execv') as execute:
            runtime.run(args)
            chdir.assert_called_once_with(Path('/srv/project'))
            execute.assert_called_once_with(str(Path('/opt/pywork/venv/bin/python')),
                [str(Path('/opt/pywork/venv/bin/python')), 'main.py', 'all'])
            self.assertEqual(str(Path('/opt/pywork/venv')), os.environ['VIRTUAL_ENV'])
            self.assertEqual(str(Path('/opt/pywork/venv')), os.environ['UV_PROJECT_ENVIRONMENT'])
            self.assertEqual('18200', os.environ['PORT'])

    def test_environment_file_is_loaded_from_fixed_root_without_overriding_parameters(self):
        args = argparse.Namespace(command=['python', 'main.py'], port=18120)
        from types import SimpleNamespace
        with patch.dict(sys.modules, {'dotenv': SimpleNamespace(load_dotenv=lambda *a, **kw: calls.append((a, kw)))}), \
                patch.dict(os.environ), patch.object(sys, 'path', list(sys.path)), \
                patch.object(runtime.os, 'chdir'), patch.object(runtime.os, 'execv'):
            calls = []
            runtime.run(args)
        self.assertEqual([((Path('/srv/project/.env'),), {'override': False})], calls)

    def test_rejects_command_paths(self):
        for command in ('/usr/bin/python', '../python', '.', '..'):
            with self.subTest(command=command), self.assertRaises(ValueError):
                runtime.run(argparse.Namespace(command=[command], port=18120))

    def test_prepare_builds_console_scripts_for_the_same_fixed_venv_as_runtime(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            code = root / 'app'
            code.mkdir(parents=True)
            (code / 'requirements.txt').write_text('')
            with patch.object(runtime, 'ROOT', code), patch.object(runtime, 'WORKSPACE', root), patch.object(runtime, 'invoke') as invoke:
                runtime.prepare(argparse.Namespace(release='test', offline=True))
            commands = [call.args[0] for call in invoke.call_args_list]
            self.assertEqual(Path('/opt/pywork/venv'), commands[0][-1])
            self.assertIn(Path('/opt/pywork/venv/bin/python'), commands[1])
            self.assertIn(Path('/opt/pywork/venv/bin/python'), commands[2])

    def test_declared_bundle_missing_manifest_stops_before_installing(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            code = root / 'app'
            code.mkdir()
            (code / 'pyproject.toml').touch()
            with patch.object(runtime, 'ROOT', code), patch.object(runtime, 'WORKSPACE', root), \
                    patch.dict(os.environ, {'SHIPYARD_DEPENDENCY_MODE': 'FULL',
                                            'SHIPYARD_DEPENDENCY_RESOURCES': '/shared-wheels'}), \
                    patch.object(runtime, 'invoke') as invoke:
                with self.assertRaisesRegex(ValueError, r'declares FULL dependencies.*manifest\.json is missing'):
                    runtime.prepare(argparse.Namespace(release='test', offline=True))
                invoke.assert_not_called()

    def test_parser_runs_without_requiring_a_release(self):
        with patch.object(sys, 'argv', ['runtime-tools.py', 'run', '--', 'python', 'main.py']), \
                patch.object(runtime, 'run') as run:
            runtime.main()
        self.assertFalse(hasattr(run.call_args.args[0], 'release'))


def launcher_bash():
    if os.name == 'nt':
        candidate = Path(os.environ.get('ProgramFiles', 'C:/Program Files')) / 'Git/bin/bash.exe'
        return str(candidate) if candidate.is_file() else None
    return shutil.which('bash')


@unittest.skipUnless(launcher_bash(), 'Bash is required for launcher regression tests')
class LauncherMountTest(unittest.TestCase):
    """Execute mount preflight, stopping at the first image job through a Docker stub."""

    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.work = self.root / 'work'
        self.cache = self.root / 'cache'
        self.bin = self.root / 'bin'
        for directory in (self.work / 'sources', self.cache, self.bin):
            directory.mkdir(parents=True)
        self.package = self.work / 'sources/demo.tar'
        self.package.write_bytes(b'test package; Docker is stubbed')
        for helper in ('runtime-tools.py', 'dependency-bundle.py'):
            (self.bin / helper).write_text('')
        docker = self.bin / 'docker'
        docker.write_text("""#!/usr/bin/env bash
printf '%s\\n' "$@" >> "$DOCKER_CALLS"
case "$1" in
    info) printf 'linux %s\\n' "${LAUNCHER_TEST_DOCKER_ARCH:-x86_64}" ;;
    image)
        case "$*" in
            *.Architecture*) printf 'sha256:%064d linux %s\\n' 0 "${LAUNCHER_TEST_IMAGE_ARCH:-amd64}" ;;
            *io.pywork.runtime*) printf '2\\n' ;;
            *io.pywork.uv.version*) printf '0.13.7\\n' ;;
        esac ;;
    run)
        if [[ "$*" == *'--mode MANAGED'* ]]; then
            if [[ "$*" == *'--offline'* ]]; then
                exit "${LAUNCHER_TEST_WHEEL_LOCAL_RESULT:-0}"
            fi
            exit 0
        elif [[ "$*" == *'--mode LEGACY'* ]]; then
            exit 0
        elif [[ "$LAUNCHER_TEST_PREPARE" == true && "$*" != *'runtime-tools.py prepare'* ]]; then
            exit 0
        elif [[ "$*" == *IMAGE_PYTHON_READY* ]]; then
            if [[ "${LAUNCHER_TEST_IMAGE_FAIL:-false}" == true ]]; then
                printf 'exec /usr/local/bin/python: no such file or directory\\n' >&2
                exit 127
            fi
            printf 'IMAGE_PYTHON_READY=/usr/local/bin/python\\n'
        else
            previous=''
            for argument in "$@"; do
                if [[ "$previous" == --env-file ]]; then
                    cp -- "$argument" "$LAUNCHER_TEST_CAPTURE_ENV"
                fi
                previous="$argument"
            done
            exit 73 # Mount preflight completed; do not execute image jobs.
        fi ;;
    inspect)
        case "$*" in
            *State.Running*) printf 'true\\n' ;;
            *) exit 1 ;;
        esac ;;
esac
exit 0
""", encoding='utf-8', newline='\n')
        docker.chmod(0o700)
        self.docker_stub = docker

    def posix(self, path):
        path = Path(path).resolve()
        if os.name == 'nt':
            return '/' + path.drive[0].lower() + path.as_posix()[2:]
        return str(path)

    def environment(self):
        env = os.environ.copy()
        for name in tuple(env):
            if name.startswith(('SHIPYARD_', 'PYWORK', 'PYTHON_MOUNTS', 'APP_COMMAND')):
                del env[name]
        env.update(PYWORK=self.posix(self.work), UV_CACHE_DIR=self.posix(self.cache),
                   PYWORK_CONTAINER_TOOLS=self.posix(self.bin / 'runtime-tools.py'),
                   DOCKER_CALLS=self.posix(self.root / 'docker-calls.log'),
                   LAUNCHER_TEST_CAPTURE_ENV=self.posix(self.root / 'container-environment.env'),
                   MSYS_NO_PATHCONV='1',
                   PATH=self.posix(self.bin) + ':/usr/bin:/bin' if os.name == 'nt'
                   else self.posix(self.bin) + ':' + env.get('PATH', '/usr/bin:/bin'))
        return env

    def launch(self, mounts=(), deploy=False, image_fails=False, container_env=(), project_env=None, online=False):
        env = self.environment()
        env['LAUNCHER_TEST_IMAGE_FAIL'] = str(image_fails).lower()
        env.update(project_env or {})
        args = [launcher_bash(), self.posix(RUNTIME / 'shipyard-python-start.sh'),
                '--project', 'demo', '--restart' if deploy else '--verify-only', '--sync',
                '--package', self.posix(self.package), '--output', self.posix(self.root / 'logs')]
        if online:
            args.append('--online')
        for mount in mounts:
            args.extend(['--mount', mount])
        for setting in container_env:
            args.extend(['--env', setting])
        if deploy:
            args.extend(['--', 'python', 'main.py'])
        self.result = subprocess.run(args, env=env, capture_output=True, text=True, encoding='utf-8', timeout=30)
        self.calls = (self.root / 'docker-calls.log').read_text()
        return self.result

    def test_managed_wheel_collection_starts_offline_and_only_retries_for_missing_wheels(self):
        stage = self.root / 'wheel-stage'
        packages = self.root / 'packages'
        stage.mkdir()
        packages.mkdir()
        environment = {'SHIPYARD_DEPENDENCY_WHEEL_STAGE': self.posix(stage),
                       'SHIPYARD_DEPENDENCY_RESOURCES': self.posix(packages),
                       'SHIPYARD_DEPENDENCY_COLLECT_ONLY': '1', 'PYTHON_ONLINE': 'true'}
        result = self.launch(deploy=True, project_env=environment)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual(1, self.calls.count('MANAGED\n'))
        self.assertNotIn('dst=/uv-cache', self.calls)
        self.assertNotIn('dst=/opt/uv/cache', self.calls)
        self.assertIn('--network\nnone\n', self.calls)
        self.assertNotIn('create\n', self.calls)
        (self.root / 'docker-calls.log').unlink()

        environment['LAUNCHER_TEST_WHEEL_LOCAL_RESULT'] = '3'
        result = self.launch(deploy=True, project_env=environment)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual(2, self.calls.count('MANAGED\n'))
        self.assertEqual(1, self.calls.count('--network\nnone\n'))
        (self.root / 'docker-calls.log').unlink()

        environment['PYTHON_ONLINE'] = 'false'
        result = self.launch(deploy=True, project_env=environment)
        self.assertEqual(2, result.returncode, result.stdout + result.stderr)
        self.assertIn('online collection is disabled', result.stderr)
        self.assertEqual(1, self.calls.count('MANAGED\n'))
        self.assertNotIn('create\n', self.calls)

    def test_direct_code_publish_does_not_retry_invalid_dependency_checks_online(self):
        stage = self.root / 'wheel-stage'
        packages = self.root / 'packages'
        stage.mkdir()
        packages.mkdir()
        environment = {'SHIPYARD_DEPENDENCY_WHEEL_STAGE': self.posix(stage),
                       'SHIPYARD_DEPENDENCY_RESOURCES': self.posix(packages),
                       'SHIPYARD_DEPENDENCY_COLLECT_ONLY': '1',
                       'LAUNCHER_TEST_WHEEL_LOCAL_RESULT': '2', 'PYTHON_ONLINE': 'true'}
        result = self.launch(deploy=True, project_env=environment)
        self.assertEqual(2, result.returncode, result.stdout + result.stderr)
        self.assertEqual(1, self.calls.count('MANAGED\n'))
        self.assertEqual(1, self.calls.count('--network\nnone\n'))
        self.assertNotIn('create\n', self.calls)

    def test_direct_code_publish_resolves_legacy_requirements_offline(self):
        stage = self.root / 'wheel-stage'
        packages = self.root / 'packages'
        stage.mkdir()
        packages.mkdir()
        (stage / 'legacy-resolver').touch()
        result = self.launch(deploy=True, project_env={
            'SHIPYARD_DEPENDENCY_WHEEL_STAGE': self.posix(stage),
            'SHIPYARD_DEPENDENCY_RESOURCES': self.posix(packages),
            'SHIPYARD_DEPENDENCY_COLLECT_ONLY': '1', 'PYTHON_ONLINE': 'false',
        })
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn('LEGACY\n', self.calls)
        self.assertEqual(2, self.calls.count('--network\nnone\n'))
        self.assertEqual(2, self.calls.count('--offline\n'))

    def test_install_cache_is_scoped_to_prepare_platform_and_image(self):
        for arch in ('amd64', 'arm64'):
            with self.subTest(arch=arch):
                self.root = Path(self.temporary.name) / arch
                self.root.mkdir()
                result = self.launch(project_env={'SHIPYARD_DEPENDENCY_MODE': 'FULL',
                    'LAUNCHER_TEST_PREPARE': 'true', 'LAUNCHER_TEST_DOCKER_ARCH': arch,
                    'LAUNCHER_TEST_IMAGE_ARCH': arch})
                self.assertEqual(73, result.returncode, result.stdout + result.stderr)
                self.assertIn('linux-' + arch + '/' + '0' * 64 + ',dst=/opt/uv/cache', self.calls)
                self.assertEqual(1, self.calls.count('dst=/opt/uv/cache'))
                self.assertIn('UV_CACHE_DIR=/opt/uv/cache', self.calls)

    def test_full_bundle_uses_container_cache_and_skips_shared_repository(self):
        missing = self.posix(self.root / 'missing')
        result = self.launch(project_env={'SHIPYARD_DEPENDENCY_MODE': 'FULL',
                                          'SHIPYARD_DEPENDENCY_RESOURCES': missing, 'UV_CACHE_DIR': missing})
        self.assertEqual(73, result.returncode, result.stdout + result.stderr)
        self.assertIn('UV_CACHE_DIR=/tmp/shipyard-uv-cache', self.calls)
        self.assertIn('SHIPYARD_DEPENDENCY_MODE=FULL', self.calls)
        self.assertNotIn('dst=/opt/uv/cache', self.calls)
        self.assertNotIn('/opt/pywork/dependency-resources', self.calls)

    def test_project_mount_cannot_hide_bundle_wheels(self):
        source = self.root / 'empty-mount'
        result = self.launch(mounts=[self.posix(source) + ':/srv/project/.shipyard-dependencies/wheels'])
        self.assertEqual(2, result.returncode, result.stdout + result.stderr)
        self.assertIn('Mount overlaps a launcher-managed path', result.stdout + result.stderr)
        self.assertFalse(source.exists())

    def test_defaults_to_gmt_plus_eight_in_verification_and_deployment(self):
        for deploy in (False, True):
            with self.subTest(deploy=deploy):
                self.root = Path(self.temporary.name) / ('deploy' if deploy else 'verify')
                self.root.mkdir()
                result = self.launch(deploy=deploy, project_env={'TZ': 'UTC'})
                self.assertEqual(73, result.returncode, result.stdout + result.stderr)
                self.assertEqual('TZ=UTC-8\n',
                                 (self.root / 'container-environment.env').read_text())
                self.assertFalse((self.root / 'logs/parameters.env').exists())

    def test_explicit_timezone_overrides_default_and_project_overrides_cli(self):
        scenarios = [
            (('TZ=UTC',), {}, 'TZ=UTC\n'),
            (('TZ=UTC', 'TZ=Asia/Tokyo'), {}, 'TZ=Asia/Tokyo\n'),
            (('TZ=UTC', 'APP_SETTING=cli'),
             {'SHIPYARD_PARAMETER_NAMES': '["TZ", "APP_SETTING"]', 'TZ': 'Asia/Tokyo', 'APP_SETTING': 'project'},
             'TZ=Asia/Tokyo\nAPP_SETTING=project\n'),
        ]
        for index, (settings, project, expected) in enumerate(scenarios):
            with self.subTest(settings=settings, project=project):
                self.root = Path(self.temporary.name) / str(index)
                self.root.mkdir()
                result = self.launch(container_env=settings, project_env=project)
                self.assertEqual(73, result.returncode, result.stdout + result.stderr)
                self.assertEqual(expected, (self.root / 'container-environment.env').read_text())
                self.assertFalse((self.root / 'logs/parameters.env').exists())

    @unittest.skipUnless(os.environ.get('PYWORK_DOCKER_TESTS') == '1' and shutil.which('docker'),
                         'Set PYWORK_DOCKER_TESTS=1 to verify timezone in the runtime image')
    def test_real_image_applies_launcher_environment_and_reports_actual_offset(self):
        launcher = (RUNTIME / 'shipyard-python-start.sh').read_text()
        platform_line = next(line for line in launcher.splitlines() if line.startswith('job platform -c '))
        platform_command = shlex.split(platform_line)[2:]
        for index, (settings, zone, offset) in enumerate([
                ((), 'UTC-8', '+0800'), (('TZ=UTC',), 'UTC', '+0000')]):
            with self.subTest(settings=settings):
                self.root = Path(self.temporary.name) / str(index)
                self.root.mkdir()
                result = self.launch(container_env=settings)
                self.assertEqual(73, result.returncode, result.stdout + result.stderr)
                result = subprocess.run([
                    'docker', 'run', '--rm', '--pull=never', '--network=none',
                    '--env-file', str(self.root / 'container-environment.env'),
                    '--entrypoint', '/usr/local/bin/python', IMAGE, *platform_command,
                ], capture_output=True, text=True, timeout=60)
                self.assertEqual(0, result.returncode, result.stdout + result.stderr)
                self.assertIn(f'CONTAINER_TIMEZONE={zone} OFFSET={offset} LOCAL_TIME=', result.stdout)

    def test_creates_multiple_nested_mount_directories_for_verification_and_deployment(self):
        for deploy in (False, True):
            with self.subTest(deploy=deploy):
                # Each invocation requires a fresh output directory.
                if deploy:
                    self.root = self.root / 'deployment'
                    self.root.mkdir()
                browsers = self.work / 'run/demo' / ('deploy browsers' if deploy else 'verify browsers')
                libraries = self.work / 'run/demo/system' / ('deploy-lib' if deploy else 'verify-lib')
                result = self.launch([self.posix(browsers) + ':/resources/browsers:ro',
                                      self.posix(libraries) + ':/resources/lib:rw'], deploy=deploy)
                self.assertEqual(73, result.returncode, result.stdout + result.stderr)
                for directory, destination, suffix in ((browsers, '/resources/browsers', ',readonly'),
                                                        (libraries, '/resources/lib', '')):
                    self.assertTrue(directory.is_dir())
                    self.assertIn('MOUNT_SOURCE_CREATED=' + self.posix(directory), result.stdout)
                    self.assertIn('type=bind,src=' + self.posix(directory) + ',dst=' + destination + suffix + '\n', self.calls)
                self.assertIn('run\n', self.calls)
                self.assertNotIn('stop\n', self.calls)
                self.assertNotIn('create\n', self.calls)

    def test_preserves_existing_file_and_directory_contents(self):
        resource = self.work / 'resources'
        resource.mkdir()
        config = resource / 'app.conf'
        config.write_text('keep this configuration')
        result = self.launch([self.posix(resource) + ':/resources', self.posix(config) + ':/srv/project/app.conf:ro'])
        self.assertEqual(73, result.returncode, result.stdout + result.stderr)
        self.assertEqual('keep this configuration', config.read_text())
        self.assertNotIn('MOUNT_SOURCE_CREATED=', result.stdout)
        self.assertIn('type=bind,src=' + self.posix(config) + ',dst=/srv/project/app.conf,readonly\n', self.calls)

    def test_rejects_invalid_mounts_before_creating_any_sources(self):
        invalid_mounts = [('/opt/pywork/venv:ro', 'Mount hides'),
                          ('/srv/project/.env:rw', 'Mount overlaps'),
                          ('/resources:ro', 'Duplicate mount'),
                          ('/elsewhere:invalid', 'mode must be'),
                          ('/a/../b:ro', 'normalized container')]
        for index, (destination, message) in enumerate(invalid_mounts):
            with self.subTest(destination=destination):
                self.root = Path(self.temporary.name) / str(index)
                self.root.mkdir()
                first = self.work / ('must-not-create-' + str(index))
                second = self.work / ('invalid-' + str(index))
                result = self.launch([self.posix(first) + ':/resources:ro',
                                      self.posix(second) + ':' + destination])
                self.assertEqual(2, result.returncode, result.stdout + result.stderr)
                self.assertIn(message, result.stdout)
                self.assertFalse(first.exists())
                self.assertFalse(second.exists())
                self.assertNotIn('run\n', self.calls)

    def test_rejects_system_library_and_binary_mounts_before_running_containers(self):
        empty = self.work / 'empty-system-libs'
        empty.mkdir()
        for index, destination in enumerate(('/usr/lib', '/usr/lib/x86_64-linux-gnu',
                                               '/lib', '/lib64', '/usr', '/usr/local/bin/python')):
            with self.subTest(destination=destination):
                self.root = Path(self.temporary.name) / str(index)
                self.root.mkdir()
                result = self.launch([self.posix(empty) + ':' + destination + ':ro'], deploy=True)
                self.assertEqual(2, result.returncode, result.stdout + result.stderr)
                self.assertIn('Mount overlaps a container runtime path:', result.stdout)
                self.assertNotIn('run\n', self.calls)
                self.assertEqual([], list(empty.iterdir()))

    def test_reports_broken_image_separately_before_creating_mount_sources(self):
        missing = self.work / 'not-created'
        result = self.launch([self.posix(missing) + ':/resources:ro'], image_fails=True)
        self.assertEqual(2, result.returncode, result.stdout + result.stderr)
        self.assertIn('Image Python cannot start without project mounts', result.stdout)
        self.assertIn('exec /usr/local/bin/python: no such file or directory', result.stdout)
        self.assertTrue((self.root / 'logs/image-python.log').is_file())
        self.assertFalse(missing.exists())
        self.assertNotIn('stop\n', self.calls)

    def test_rejects_x86_image_on_arm_without_starting_container(self):
        result = self.launch(project_env={'LAUNCHER_TEST_DOCKER_ARCH': 'aarch64'})
        self.assertEqual(2, result.returncode, result.stdout + result.stderr)
        self.assertIn('linux/amd64; Docker requires linux/arm64', result.stderr)
        self.assertNotIn('run\n', self.calls)

    def test_pins_arm_platform_for_all_preparation_containers(self):
        result = self.launch(project_env={'LAUNCHER_TEST_DOCKER_ARCH': 'aarch64', 'LAUNCHER_TEST_IMAGE_ARCH': 'arm64'})
        self.assertEqual(73, result.returncode, result.stdout + result.stderr)
        self.assertIn('PLATFORM=linux/arm64', result.stdout)
        self.assertIn('--platform\nlinux/arm64\n', self.calls)

    def test_deployment_log_content_is_fully_streamed_with_its_path(self):
        result = self.launch()
        self.assertEqual(73, result.returncode, result.stdout + result.stderr)
        log = self.root / 'logs/deploy.log'
        self.assertEqual(log.read_text(encoding='utf-8'), result.stdout)
        self.assertIn('DEPLOY_LOG=' + self.posix(log), result.stdout)
        self.assertIn('STEP=image-python', result.stdout)
        self.assertIn('STEP=platform', result.stdout)
        self.assertIn('ERROR: Container step failed: platform', result.stdout)
        self.assertIn('EXIT_CODE=73 LOG_DIR=', result.stdout)
        self.assertEqual(1, result.stdout.count('IMAGE_PYTHON_READY=/usr/local/bin/python'))
        self.assertEqual('', result.stderr)

    def test_failed_container_output_and_path_are_streamed_before_cleanup(self):
        for index, mode in enumerate(('application-error', 'docker-error', 'empty')):
            with self.subTest(mode=mode):
                self.root = Path(self.temporary.name) / str(index)
                self.root.mkdir()
                output = self.root / 'logs'
                output.mkdir()
                self.docker_stub.write_text("""#!/usr/bin/env bash
printf '%s\\n' "$@" >> "$DOCKER_CALLS"
case "$1" in
    inspect)
        case "$*" in
            *io.pywork.managed*) printf '1\\n' ;;
            *io.pywork.project*) printf 'demo\\n' ;;
        esac ;;
    logs)
        case "$LAUNCHER_TEST_LOG_MODE" in
            application-error) printf 'Traceback (most recent call last):\\nRuntimeError: Nacos configuration read failed\\n' ;;
            docker-error) printf 'Docker log reader failed\\n' >&2; exit 55 ;;
        esac ;;
    rm) printf 'CONTAINER_REMOVED\\n' ;;
esac
""", encoding='utf-8', newline='\n')
                launcher = (RUNTIME / 'shipyard-python-start.sh').read_text()
                functions = launcher[launcher.index('managed() {'):launcher.index('trap cleanup EXIT')]
                logging_start = launcher[launcher.index('exec > >(tee'):launcher.index("printf 'IMAGE=")]
                script = '\n'.join([
                    'set -euo pipefail',
                    'project=demo; name=shipyard-demo',
                    "parameter_env=''; backup=''; old_current=''",
                    'switched=0; new_created=1; old_stopped=0; success=0; restart=1',
                    'output="$LAUNCHER_TEST_OUTPUT"; lock="$output/lock"', logging_start,
                    'mkdir -- "$lock"', functions, 'trap cleanup EXIT', 'exit 17', ''])
                env = self.environment()
                env.update(LAUNCHER_TEST_OUTPUT=self.posix(output), LAUNCHER_TEST_LOG_MODE=mode)
                result = subprocess.run([launcher_bash(), '-s'], input=script, env=env,
                                        capture_output=True, text=True, encoding='utf-8', timeout=15)
                self.assertEqual(17, result.returncode, result.stdout + result.stderr)
                self.assertIn('FAILED_CONTAINER_LOG=' + self.posix(output) + '/failed-container.log', result.stdout)
                self.assertIn('EXIT_CODE=17 LOG_DIR=', result.stdout)
                self.assertEqual((output / 'deploy.log').read_text(encoding='utf-8'), result.stdout)
                self.assertIn('DEPLOY_LOG=' + self.posix(output) + '/deploy.log', result.stdout)
                self.assertIn('--- End container output ---', result.stdout)
                expected = {'application-error': 'RuntimeError: Nacos configuration read failed',
                            'docker-error': 'Docker log reader failed',
                            'empty': 'Container produced no log output.'}[mode]
                self.assertIn(expected, result.stdout)
                if mode != 'empty':
                    self.assertIn(expected, (output / 'failed-container.log').read_text())
                else:
                    self.assertEqual('', (output / 'failed-container.log').read_text())
                self.assertFalse((output / 'lock').exists())
                calls = (self.root / 'docker-calls.log').read_text()
                self.assertIn('logs\n--tail\n120\nshipyard-demo', calls)
                self.assertIn('rm\n-f\nshipyard-demo', calls)
                self.assertLess(calls.index('logs\n'), calls.index('rm\n'))

    def test_successful_deployment_removes_rollback_backup_container(self):
        output = self.root / 'logs'
        output.mkdir()
        workspace = self.root / 'workspace'
        releases = workspace / 'releases'
        old_release = releases / '20261121-010203-123'
        old_release.mkdir(parents=True)
        (workspace / 'code').mkdir(parents=True)
        (workspace / 'venv').mkdir()
        self.docker_stub.write_text("""#!/usr/bin/env bash
printf '%s\\n' "$@" >> "$DOCKER_CALLS"
case "$1" in
    inspect)
        case "$*" in
            *io.pywork.managed*) printf '1\\n' ;;
            *io.pywork.project*) printf 'demo\\n' ;;
        esac ;;
    rm) printf 'CONTAINER_REMOVED\\n' ;;
esac
""", encoding='utf-8', newline='\n')
        launcher = (RUNTIME / 'shipyard-python-start.sh').read_text()
        functions = launcher[launcher.index('managed() {'):launcher.index('trap cleanup EXIT')]
        logging_start = launcher[launcher.index('exec > >(tee'):launcher.index("printf 'IMAGE=")]
        script = '\n'.join([
            'set -euo pipefail',
            'project=demo; name=shipyard-demo; backup=shipyard-demo-backup-20261122-010203-123',
            "parameter_env=''; old_current=''",
            'workspace="$LAUNCHER_TEST_WORKSPACE"; release=20261122-010203-123',
            'switched=0; new_created=0; old_stopped=1; success=1; restart=1',
            'output="$LAUNCHER_TEST_OUTPUT"; lock="$output/lock"', logging_start,
            'mkdir -- "$lock"', functions, 'trap cleanup EXIT', 'exit 0', ''])
        env = self.environment()
        env.update(LAUNCHER_TEST_OUTPUT=self.posix(output), LAUNCHER_TEST_WORKSPACE=self.posix(workspace))
        result = subprocess.run([launcher_bash(), '-s'], input=script, env=env,
                                capture_output=True, text=True, encoding='utf-8', timeout=15)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn('PREVIOUS_CONTAINER_REMOVED=shipyard-demo-backup-', result.stdout)
        self.assertNotIn('PREVIOUS_CONTAINER_RETAINED=', result.stdout)
        calls = (self.root / 'docker-calls.log').read_text()
        self.assertIn('rm\nshipyard-demo-backup-', calls)
        self.assertFalse((output / 'lock').exists())
        self.assertTrue(old_release.is_dir())
        self.assertTrue((workspace / 'code').is_dir())
        self.assertTrue((workspace / 'venv').is_dir())

    def test_reports_directory_creation_failure_before_starting_containers(self):
        parent_file = self.work / 'file'
        parent_file.write_text('preserved')
        result = self.launch([self.posix(parent_file) + '/child:/resources:rw'], deploy=True)
        self.assertEqual(2, result.returncode, result.stdout + result.stderr)
        self.assertIn('Cannot create mount source directory:', result.stdout)
        self.assertEqual('preserved', parent_file.read_text())
        self.assertNotIn('create\n', self.calls)
        self.assertNotIn('stop\n', self.calls)
        self.assertFalse((self.work / 'run/demo/.container-deploy.lock').exists())

    def test_runtime_rollback_restores_both_directories_after_partial_switch(self):
        project = self.work / 'run/demo'
        staging = project / '.staging/attempt'
        for directory in (project / 'code', staging / 'previous-code', staging / 'previous-venv', staging / 'venv'):
            directory.mkdir(parents=True)
            (directory / 'identity').write_text(directory.name)
        launcher = (RUNTIME / 'shipyard-python-start.sh').read_text(encoding='utf-8')
        restore = launcher[launcher.index('restore_runtime_directories() {'):launcher.index('cleanup() {')]
        environment = self.environment()
        environment.update(project_root=self.posix(project), staging=self.posix(staging))
        subprocess.run([launcher_bash(), '-s'], input='set -eu\n' + restore + '\nrestore_runtime_directories\n',
                       env=environment, check=True, text=True, encoding='utf-8', timeout=15)
        self.assertEqual('previous-code', (project / 'code/identity').read_text())
        self.assertEqual('previous-venv', (project / 'venv/identity').read_text())
        self.assertEqual('code', (staging / 'code/identity').read_text())
        self.assertEqual('venv', (staging / 'venv/identity').read_text())

    def test_rejects_dangling_symlink_without_creating_its_target(self):
        link = self.work / 'dangling'
        target = self.work / 'absent'
        try:
            link.symlink_to(target, target_is_directory=True)
        except OSError as error:
            if os.name == 'nt' and getattr(error, 'winerror', None) == 1314:
                self.skipTest('Windows does not grant native symlink creation privileges')
            raise
        result = self.launch([self.posix(self.work) + '/dangling:/resources:ro'])
        self.assertEqual(2, result.returncode, result.stdout + result.stderr)
        self.assertIn('Mount source is a dangling symlink:', result.stdout)
        self.assertFalse(target.exists())

    def test_accepts_empty_mount_list_with_nounset_enabled(self):
        result = self.launch()
        self.assertEqual(73, result.returncode, result.stdout + result.stderr)
        self.assertNotIn('MOUNT_SOURCE_CREATED=', result.stdout)


@unittest.skipUnless(os.environ.get('PYWORK_DOCKER_TESTS') == '1' and shutil.which('docker'),
                     'Set PYWORK_DOCKER_TESTS=1 to test with the preloaded runtime image')
class DockerRuntimeLayoutTest(unittest.TestCase):
    def docker(self, *args, check=True):
        result = subprocess.run(['docker', *map(str, args)], capture_output=True, text=True, timeout=60)
        if check and result.returncode:
            self.fail(result.stdout + result.stderr)
        return result

    def mount(self, source, target, readonly=False):
        return ['--mount', 'type=bind,src=' + str(source.resolve()) + ',dst=' + target + (',readonly' if readonly else '')]

    def test_managed_wheel_collection_resumes_online_and_reuses_repository_offline(self):
        code = r"""
import functools, hashlib, http.server, io, json, os, shutil, subprocess, tarfile, threading, zipfile
from pathlib import Path

work = Path('/work')
resources = Path('/wheel-resources')
workspace = Path('/opt/pywork/workspace')
for path in (work, resources, workspace):
    path.mkdir(parents=True, exist_ok=True)
index = Path('/tmp/test-index')
filename = 'managed_probe-1.0-py3-none-any.whl'
package_page = index / 'simple/managed-probe'
package_page.mkdir(parents=True)
wheel = index / filename
with zipfile.ZipFile(wheel, 'w') as z:
    z.writestr('managed_probe-1.0.dist-info/METADATA', 'Metadata-Version: 2.1\nName: managed-probe\nVersion: 1.0\n')
    z.writestr('managed_probe-1.0.dist-info/WHEEL', 'Wheel-Version: 1.0\nRoot-Is-Purelib: true\nTag: py3-none-any\n')
    z.writestr('managed_probe-1.0.dist-info/RECORD', '')
    z.writestr('managed_probe.py', 'READY = True\n')
sha = hashlib.sha256(wheel.read_bytes()).hexdigest()
(package_page / 'index.html').write_text(f'<a href="/{filename}#sha256={sha}">{filename}</a>')
server = http.server.ThreadingHTTPServer(('127.0.0.1', 0), functools.partial(http.server.SimpleHTTPRequestHandler, directory=index))
threading.Thread(target=server.serve_forever, daemon=True).start()
base_url = f'http://127.0.0.1:{server.server_port}'
project = f'''[project]
name = "app"
version = "1.0"
requires-python = ">=3.11"
dependencies = ["managed-probe==1.0"]

[[tool.uv.index]]
name = "integration"
url = "{base_url}/simple"
default = true
'''
lock = f'''version = 1
revision = 3
requires-python = ">=3.11"

[[package]]
name = "app"
version = "1.0"
source = {{ virtual = "." }}
dependencies = [{{ name = "managed-probe" }}]

[package.metadata]
requires-dist = [{{ name = "managed-probe", specifier = "==1.0" }}]

[[package]]
name = "managed-probe"
version = "1.0"
source = {{ registry = "{base_url}/simple" }}
wheels = [{{ url = "{base_url}/{filename}", hash = "sha256:{sha}", size = {wheel.stat().st_size} }}]
'''
with tarfile.open('/incoming.tar', 'w') as tar:
    for name, text in {'pyproject.toml': project, 'uv.lock': lock}.items():
        data = text.encode()
        member = tarfile.TarInfo(name)
        member.size = len(data)
        tar.addfile(member, io.BytesIO(data))
image = 'sha256:' + 'a' * 64
collector = ['/usr/local/bin/python', '/opt/pywork/dependency-bundle.py', '--mode', 'MANAGED', '--image-id', image]
env = dict(os.environ, UV_CACHE_DIR='/tmp/collector-cache', UV_PYTHON_DOWNLOADS='never', UV_LINK_MODE='copy')
assert subprocess.run([*collector, '--offline'], env=env).returncode == 3
assert not (work / 'install/managed-wheels.json').exists()
subprocess.run(collector, env=env, check=True)
manifest = json.loads((work / 'install/managed-wheels.json').read_text())
assert manifest['files'] == [{'fileName': filename, 'sha256': sha, 'sourceHashes': [], 'origin': 'COLLECTED'}]
server.shutdown()
shutil.copyfile(work / 'install/wheels' / filename, resources / filename)
for item in work.iterdir():
    if item.is_dir():
        shutil.rmtree(item)
    else:
        item.unlink()
subprocess.run([*collector, '--offline'], env=env, check=True)
assert (work / 'install/wheels' / filename).is_file()
(workspace / '.staging/reuse').mkdir(parents=True)
shutil.copytree(work / 'code', '/srv/project', dirs_exist_ok=True)
(Path('/srv/project') / '.shipyard-runtime-receipt.json').write_text(json.dumps({'archive_sha256': manifest['archiveSha256']}))
subprocess.run(['/usr/local/bin/python', '/opt/pywork/runtime-tools.py', 'prepare', '--release', 'reuse', '--offline'],
               env=dict(env, SHIPYARD_DEPENDENCY_WHEEL_STAGE=str(work / 'install'), SHIPYARD_DEPENDENCY_IMAGE_ID=image), check=True)
subprocess.run(['/opt/pywork/venv/bin/python', '-c', 'import managed_probe; assert managed_probe.READY'], check=True)
print('MANAGED_WHEEL_REUSE_OK')
"""
        tools = [*self.mount(RUNTIME / 'runtime-tools.py', '/opt/pywork/runtime-tools.py', True),
                 *self.mount(RUNTIME / 'dependency-bundle.py', '/opt/pywork/dependency-bundle.py', True)]
        result = self.docker('run', '--rm', '--pull=never', '--network=none', *tools,
                             '--entrypoint', '/usr/local/bin/python', IMAGE, '-c', code)
        self.assertIn('MANAGED_WHEEL_REUSE_OK', result.stdout)

    def test_full_bundle_installs_with_only_the_wheels_in_the_tar(self):
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            workspace = work / 'workspace'
            workspace.mkdir()
            tools = [*self.mount(RUNTIME / 'runtime-tools.py', '/opt/pywork/runtime-tools.py', True),
                     *self.mount(RUNTIME / 'dependency-bundle.py', '/opt/pywork/dependency-bundle.py', True)]
            runtime_id = self.docker('run', '--rm', '--pull=never', '--network=none', *tools,
                                     '--entrypoint', '/usr/local/bin/python', IMAGE, '-c',
                                     "import runpy, json; print(json.dumps(runpy.run_path('/opt/pywork/dependency-bundle.py')['runtime_identity']()))")
            wheel = io.BytesIO()
            with zipfile.ZipFile(wheel, 'w') as z:
                z.writestr('offline_probe-1.0.dist-info/METADATA',
                           'Metadata-Version: 2.1\nName: offline-probe\nVersion: 1.0\n')
                z.writestr('offline_probe-1.0.dist-info/WHEEL',
                           'Wheel-Version: 1.0\nRoot-Is-Purelib: true\nTag: py3-none-any\n')
                z.writestr('offline_probe-1.0.dist-info/RECORD', '')
                z.writestr('offline_probe.py', 'READY = True\n')
            wheel_bytes = wheel.getvalue()
            wheel_sha = hashlib.sha256(wheel_bytes).hexdigest()
            filename = 'offline_probe-1.0-py3-none-any.whl'
            project = b'[project]\nname = "bundle-demo"\nversion = "1.0"\nrequires-python = ">=3.11"\ndependencies = ["offline-probe==1.0"]\n'
            lock = f'''version = 1
revision = 3
requires-python = ">=3.11"

[[package]]
name = "bundle-demo"
version = "1.0"
source = {{ virtual = "." }}
dependencies = [{{ name = "offline-probe" }}]

[package.metadata]
requires-dist = [{{ name = "offline-probe", specifier = "==1.0" }}]

[[package]]
name = "offline-probe"
version = "1.0"
source = {{ registry = "https://pypi.org/simple" }}
wheels = [{{ url = "https://files.example.invalid/{filename}", hash = "sha256:{wheel_sha}", size = {len(wheel_bytes)} }}]
'''.encode()
            manifest = {'format': 'shipyard-python-dependencies', 'version': 1, 'mode': 'FULL',
                        'runtime': json.loads(runtime_id.stdout), 'lockSha256': hashlib.sha256(lock).hexdigest(),
                        'files': [{'name': filename, 'sha256': wheel_sha, 'size': len(wheel_bytes), 'included': True}]}
            archive = work / 'full.tar'

            def write_archive(target, bundle_manifest, embedded_wheels):
                members = {'pyproject.toml': project, 'uv.lock': lock,
                           '.shipyard-dependencies/manifest.json': json.dumps(bundle_manifest).encode()}
                members.update({'.shipyard-dependencies/wheels/' + name: data for name, data in embedded_wheels.items()})
                with tarfile.open(target, 'w') as tar:
                    for name, content in members.items():
                        info = tarfile.TarInfo(name)
                        info.size = len(content)
                        tar.addfile(info, io.BytesIO(content))

            def preflight(target, mode, *, expected=0, output=None):
                stage_mount = self.mount(output, '/wheel-stage') if output else []
                stage_args = ['--repository-wheel-output', '/wheel-stage/repository-wheels'] if output else []
                result = self.docker('run', '--rm', '--pull=never', '--network=none', *tools,
                                   *self.mount(target, '/incoming.tar', True),
                                   *self.mount(workspace, '/project-runtime', True), *stage_mount,
                                   '--entrypoint', '/usr/local/bin/python', IMAGE,
                                   '/opt/pywork/dependency-bundle.py', '--mode', 'PREFLIGHT', '--image-id', 'test',
                                   '--expected-mode', mode, *stage_args, check=False)
                self.assertEqual(expected, result.returncode, result.stdout + result.stderr)
                return result

            write_archive(archive, manifest, {filename: wheel_bytes})
            empty = work / 'missing.tar'
            write_archive(empty, {**manifest, 'files': []}, {})
            self.assertIn('WHEEL_MISSING: offline-probe==1.0', preflight(empty, 'FULL', expected=2).stdout)
            stage = work / 'repository-stage'
            stage.mkdir()
            self.assertIn('DEPENDENCY_PREFLIGHT_PASS', preflight(archive, 'FULL', output=stage).stdout)
            repository = stage / 'repository-wheels'
            self.assertEqual(wheel_bytes, (repository / filename).read_bytes())
            plain = work / 'code-update.tar'
            with tarfile.open(plain, 'w') as tar:
                for name, content in {'pyproject.toml': project, 'uv.lock': lock}.items():
                    info = tarfile.TarInfo(name)
                    info.size = len(content)
                    tar.addfile(info, io.BytesIO(content))
            collection = work / 'collection'
            collection.mkdir()
            reused = self.docker('run', '--rm', '--pull=never', '--network=none', *tools,
                                 *self.mount(plain, '/incoming.tar', True), *self.mount(collection, '/work'),
                                 *self.mount(repository, '/wheel-resources', True),
                                 '--entrypoint', '/usr/local/bin/python', IMAGE,
                                 '/opt/pywork/dependency-bundle.py', '--mode', 'MANAGED', '--image-id', 'test', '--offline')
            self.assertIn('WHEEL_SET_READY=1', reused.stdout)
            self.assertFalse((workspace / '.runtime').exists())
            self.assertFalse((workspace / '.staging').exists())

            common = [*tools, *self.mount(workspace, '/opt/pywork/workspace'),
                      '-e', 'UV_CACHE_DIR=/tmp/shipyard-uv-cache', '-e', 'SHIPYARD_DEPENDENCY_MODE=FULL']
            self.docker('run', '--rm', '--pull=never', '--network=none', *common,
                        *self.mount(archive, '/opt/pywork/incoming.tar', True),
                        '--entrypoint', '/usr/local/bin/python', IMAGE, '/opt/pywork/runtime-tools.py',
                        'stage', '--release', 'full')
            code = workspace / '.staging/full/code'
            prepared = self.docker('run', '--rm', '--pull=never', '--network=none', *common,
                                   '--tmpfs', '/opt/pywork/venv:exec', *self.mount(code, '/srv/project'),
                                   '--workdir', '/srv/project', '--entrypoint', '/bin/sh', IMAGE, '-ec',
                                   '/usr/local/bin/python /opt/pywork/runtime-tools.py prepare --release full --offline; '
                                   '/opt/pywork/venv/bin/python -c "import offline_probe; assert offline_probe.READY"')
            self.assertIn('DEPENDENCY_SOURCE=bundle', prepared.stdout)

            # The release currently running is the declared DELTA base.
            (workspace / 'code').mkdir()
            (workspace / 'code/uv.lock').write_bytes(lock)
            base_artifact = 'a' * 64
            (workspace / 'code/.shipyard-runtime-receipt.json').write_text(json.dumps({'archive_sha256': base_artifact}))
            delta = work / 'delta.tar'
            write_archive(delta, {**manifest, 'mode': 'DELTA', 'baseLockSha256': manifest['lockSha256'],
                                  'baseArtifactSha256': base_artifact,
                                  'files': [{**manifest['files'][0], 'included': False}]}, {})
            cached = workspace / '.runtime/dependency-wheels' / wheel_sha / filename
            delta_stage = work / 'delta-stage'
            delta_stage.mkdir()
            self.assertIn('DEPENDENCY_PREFLIGHT_PASS', preflight(delta, 'DELTA', output=delta_stage).stdout)
            self.assertEqual(wheel_bytes, (delta_stage / 'repository-wheels' / filename).read_bytes())
            cached.unlink()
            self.assertIn('WHEEL_MISSING: ' + filename, preflight(delta, 'DELTA', expected=2).stdout)

    def test_legacy_requirements_preflight_reports_missing_dependency_without_installing(self):
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            resources = work / 'repository'
            resources.mkdir()
            archive = work / 'legacy.tar'
            requirements = b'shipyard-missing-probe==12.34\n'
            with tarfile.open(archive, 'w') as tar:
                info = tarfile.TarInfo('requirements.txt')
                info.size = len(requirements)
                tar.addfile(info, io.BytesIO(requirements))
            result = self.docker('run', '--rm', '--pull=never', '--network=none',
                                 *self.mount(work, '/work'), *self.mount(resources, '/wheel-resources', True),
                                 *self.mount(archive, '/incoming.tar', True),
                                 *self.mount(RUNTIME / 'dependency-bundle.py', '/opt/dependency-bundle.py', True),
                                 '--entrypoint', '/usr/local/bin/python', IMAGE, '/opt/dependency-bundle.py',
                                 '--mode', 'LEGACY', '--image-id', 'test', '--offline', check=False)
            self.assertEqual(1, result.returncode, result.stdout + result.stderr)
            self.assertIn('DEPENDENCY_RESOLUTION_FAILED: ', result.stdout)
            self.assertIn('shipyard-missing-probe', result.stdout)
            self.assertEqual({'repository', 'legacy.tar', 'resolver'}, {path.name for path in work.iterdir()})

    def test_two_releases_use_fixed_paths_and_project_declared_resources(self):
        self.docker('image', 'inspect', IMAGE)
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            workspace = work / 'workspace'
            workspace.mkdir()
            (workspace / 'config').mkdir()
            (workspace / 'config/.env').write_text('LAYOUT_TEST=generic\n')
            cache = work / 'cache'
            cache.mkdir()
            resource = work / 'shared-resource'
            resource.mkdir()
            (resource / 'original.txt').write_text('preserved-original')
            common = [*self.mount(RUNTIME / 'runtime-tools.py', '/opt/pywork/runtime-tools.py', True),
                      *self.mount(cache, '/opt/uv/cache'), '-e', 'UV_CACHE_DIR=/opt/uv/cache']
            names = []
            try:
                for version in ('first', 'second'):
                    archive = work / (version + '.tar')
                    payload = {
                        'main.py': 'print("entrypoint")',
                        'requirements.txt': '',
                        'config/settings.json': json.dumps({'resource': 'custom-vault', 'version': version}),
                        'data/packaged.txt': 'application-owned-directory',
                        '.runtime/packaged.txt': 'application-owned-runtime',
                    }
                    with tarfile.open(archive, 'w') as tar:
                        for name, value in payload.items():
                            content = value.encode()
                            info = tarfile.TarInfo(name)
                            info.size = len(content)
                            tar.addfile(info, io.BytesIO(content))
                    administrative = [*common, *self.mount(workspace, '/opt/pywork/workspace'),
                                      *self.mount(archive, '/opt/pywork/incoming.tar', True)]
                    self.docker('run', '--rm', '--pull=never', '--network=none', *administrative,
                                '--entrypoint', '/usr/local/bin/python', IMAGE,
                                '/opt/pywork/runtime-tools.py', 'stage', '--release', version)
                    release = workspace / '.staging' / version
                    code = release / 'code'
                    self.assertTrue((code / 'data/packaged.txt').is_file())
                    self.assertTrue((code / '.runtime/packaged.txt').is_file())
                    self.assertFalse((code / '.env').is_symlink())
                    self.assertFalse((code / 'custom-vault').exists())
                    venv = release / 'venv'
                    venv.mkdir()
                    self.docker('run', '--rm', '--pull=never', '--network=none', *administrative,
                                *self.mount(venv, '/opt/pywork/venv'), *self.mount(code, '/srv/project'),
                                '--workdir', '/srv/project', '--entrypoint', '/usr/local/bin/python', IMAGE,
                                '/opt/pywork/runtime-tools.py', 'prepare', '--release', version, '--offline')
                    # Install a real console entrypoint to catch absolute shebang regressions.
                    wheel = work / 'layout_probe-1.0-py3-none-any.whl'
                    with zipfile.ZipFile(wheel, 'w') as z:
                        z.writestr('layout_probe-1.0.dist-info/METADATA', 'Metadata-Version: 2.1\nName: layout-probe\nVersion: 1.0\n')
                        z.writestr('layout_probe-1.0.dist-info/WHEEL', 'Wheel-Version: 1.0\nGenerator: test\nRoot-Is-Purelib: true\nTag: py3-none-any\n')
                        z.writestr('layout_probe-1.0.dist-info/entry_points.txt', '[console_scripts]\nlayout-probe = layout_probe:main\n')
                        z.writestr('layout_probe-1.0.dist-info/RECORD', '')
                        z.writestr('layout_probe.py', '''import json, os, sys
from pathlib import Path
from http.server import BaseHTTPRequestHandler, HTTPServer

def main():
    root = Path.cwd()
    config = json.loads((root / "config/settings.json").read_text())
    storage = root / config["resource"]
    report = {"root": str(root), "venv": sys.prefix, "version": config["version"],
              "content": (storage / "original.txt").read_text(),
              "configured_data_env": "OMNI_DATA_DIR" in os.environ}
    (storage / (config["version"] + ".json")).write_text(json.dumps(report))
    print(json.dumps(report), flush=True)
    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            self.send_response(200)
            self.end_headers()
            self.wfile.write(b"ok")
    HTTPServer(("0.0.0.0", int(os.environ["PORT"])), Handler).serve_forever()
''')
                    self.docker('run', '--rm', '--pull=never', '--network=none', *common,
                                *self.mount(venv, '/opt/pywork/venv'), *self.mount(wheel, '/layout_probe-1.0-py3-none-any.whl', True),
                                '--entrypoint', '/usr/local/bin/uv', IMAGE, 'pip', 'install', '--offline',
                                '--no-index', '--python', '/opt/pywork/venv/bin/python', '/layout_probe-1.0-py3-none-any.whl')
                    script = (venv / 'bin/layout-probe').read_text()
                    self.assertIn('/opt/pywork/venv/bin/python', script)
                    self.assertNotIn('/releases/', script)
                    name = 'shipyard-layout-test-' + uuid.uuid4().hex
                    names.append(name)
                    self.docker('run', '-d', '--pull=never', '--network=none', '--name', name,
                                *common, *self.mount(code, '/srv/project'),
                                *self.mount(venv, '/opt/pywork/venv'),
                                *self.mount(workspace / 'config/.env', '/srv/project/.env', True),
                                *self.mount(resource, '/srv/project/custom-vault'), '--workdir', '/srv/project',
                                '--entrypoint', '/usr/local/bin/python', IMAGE,
                                '/opt/pywork/runtime-tools.py', 'run', '--', 'layout-probe')
                    self.wait_healthy(name)
                    report = json.loads((resource / (version + '.json')).read_text())
                    self.assertEqual('/srv/project', report['root'])
                    self.assertEqual('/opt/pywork/venv', report['venv'])
                    self.assertEqual(version, report['version'])
                    self.assertEqual('preserved-original', report['content'])
                    self.assertFalse(report['configured_data_env'])
                    self.assertNotIn('/releases/', json.dumps(report))
                    self.docker('stop', '-t', '1', name)
                # A retained old container still starts with its own code and venv.
                (resource / 'first.json').unlink()
                self.docker('start', names[0])
                self.wait_healthy(names[0])
                self.assertEqual('first', json.loads((resource / 'first.json').read_text())['version'])
                self.assertEqual('preserved-original', (resource / 'original.txt').read_text())
            finally:
                for name in names:
                    self.docker('rm', '-f', name, check=False)
                # Linux-created venv/cache symlinks are not traversable by Windows
                # shutil. Remove only this test's verified temporary contents in
                # Linux before TemporaryDirectory removes the empty host folder.
                self.assertEqual(Path(tempfile.gettempdir()).resolve(), work.resolve().parent)
                self.docker('run', '--rm', '--pull=never', '--network=none',
                            *self.mount(work, '/test-work'), '--entrypoint', '/usr/local/bin/python',
                            IMAGE, '-c', 'from pathlib import Path; import shutil; '
                            '[(p.unlink() if p.is_symlink() or not p.is_dir() else shutil.rmtree(p)) '
                            'for p in Path("/test-work").iterdir()]')

    def wait_healthy(self, name):
        deadline = time.monotonic() + 20
        while time.monotonic() < deadline:
            result = self.docker('exec', name, '/usr/local/bin/python',
                                 '/opt/pywork/runtime-tools.py', 'health', '--port', '18120', check=False)
            if result.returncode == 0:
                return
            time.sleep(0.2)
        self.fail(self.docker('logs', name, check=False).stdout)


if __name__ == '__main__':
    unittest.main()
