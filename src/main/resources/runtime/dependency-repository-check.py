# @author xiesong
# @date 2026-11-19
# @description 在选定运行镜像中断网验证发布包锁文件、依赖资源和实际安装兼容性
from __future__ import annotations
import json
from pathlib import Path
import subprocess
import sys
import traceback
import importlib.util

spec = importlib.util.spec_from_file_location('dependency_bundle', '/work/dependency-bundle.py')
bundle = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bundle)
from pip._vendor.packaging.utils import canonicalize_name, parse_sdist_filename


def local_sources(repository):
    sources = {}
    for file in repository.iterdir():
        if not file.is_file() or file.is_symlink():
            continue
        try:
            name, version = parse_sdist_filename(file.name)
        except ValueError:
            continue
        sources.setdefault(name, []).append((version, bundle.digest(file)))
    return sources


def check():
    work = Path('/work')
    unpacked = work / 'target'
    unpacked.mkdir()
    _, _, code = bundle.read_release(work / 'target.zip', unpacked)
    pinned = work / 'requirements.txt'
    bundle.requirements(code, pinned, offline=True)
    repository = Path('/wheel-resources')
    portable = code / bundle.MARKER
    if portable.exists():
        full = json.loads((portable / 'manifest.json').read_text())
        if full.get('mode') == 'DELTA':
            raise ValueError('增量制品需要前置版本，请选择原始版本或完整依赖版本执行独立检测')
        # Give a portable artifact the same isolated wheel source as its deployment.
        repository = bundle.prepare_bundle(code, work / 'project')
        bundle.add_wheel_hashes(pinned, repository)
    rows = list(bundle.active_pins(pinned.read_text()))
    wheels = work / 'verify-wheels'
    wheels.mkdir()
    selected, uncovered = bundle.select_repository_wheels(rows, repository, wheels)
    reasons = {line: reason for line, _, _, reason in uncovered}
    sources = local_sources(repository) if uncovered else {}
    missing, coverage = [], []
    for line, requirement, hashes in rows:
        info = {'name': requirement.name, 'version': str(requirement.specifier)}
        if line not in reasons:
            coverage.append({**info, 'status': 'WHEEL'})
            continue
        has_source = any(version in requirement.specifier and sha in hashes for version, sha in
                         sources.get(canonicalize_name(requirement.name), ()))
        coverage.append({**info, 'status': 'SOURCE' if has_source else 'MISSING'})
        reason = reasons[line] + ('，已入库锁定源码，待构建 Wheel' if has_source else '')
        missing.append({**info, 'reason': reason})
    result = {'state': 'MISSING' if missing else 'SUCCESS', 'checked': len(rows), 'missing': missing,
              'runtime': bundle.runtime_identity(), 'coverage': coverage}
    if not missing:
        bundle.write_selected_requirements(pinned, selected)
        venv = work / 'verify-venv'
        try:
            subprocess.run(['/usr/local/bin/uv', 'venv', '--python', sys.executable, str(venv)], check=True)
            subprocess.run(['/usr/local/bin/uv', 'pip', 'sync', '--offline', '--no-index', '--find-links', str(wheels),
                            '--only-binary', ':all:', '--require-hashes', '--allow-empty-requirements',
                            '--python', str(venv / 'bin/python'), str(pinned)], check=True)
            subprocess.run(['/usr/local/bin/uv', 'pip', 'check', '--python', str(venv / 'bin/python')], check=True)
        except subprocess.CalledProcessError:
            result.update(state='FAILED', message='离线试装失败，请查看安装日志和仓库覆盖明细')
    return result


if __name__ == '__main__':
    try:
        result = check()
    except Exception as error:
        traceback.print_exc()
        result = {'state': 'FAILED', 'missing': [], 'message': str(error)}
    Path('/work/check-result.json').write_text(json.dumps(result, ensure_ascii=False))
    print('DEPENDENCY_CHECK=' + result['state'], flush=True)
