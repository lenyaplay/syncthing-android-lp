import argparse
import os
import platform
import re
import shutil
import subprocess
import sys
import tarfile
from pathlib import Path
from urllib.request import urlretrieve

PLATFORM_DIRS = {
    'Windows': 'windows-x86_64',
    'Linux': 'linux-x86_64',
    'Darwin': 'darwin-x86_64',
}

# Leave empty to auto-detect version by 'git describe'.
FORCE_DISPLAY_SYNCTHING_VERSION = ''
FILENAME_ANDROID_BINARY = 'libsyncthingnative.so'

BUILD_TARGETS = [
    {
        'arch': 'arm',
        'goarch': 'arm',
        'jni_dir': 'armeabi-v7a',
        'cc': 'armv7a-linux-androideabi{}-clang',
    },
    {
        'arch': 'arm64',
        'goarch': 'arm64',
        'jni_dir': 'arm64-v8a',
        'cc': 'aarch64-linux-android{}-clang',
    },
    {
        'arch': 'x86',
        'goarch': '386',
        'jni_dir': 'x86',
        'cc': 'i686-linux-android{}-clang',
    },
    {
        'arch': 'x86_64',
        'goarch': 'amd64',
        'jni_dir': 'x86_64',
        'cc': 'x86_64-linux-android{}-clang',
    },
]


def fail(message: str) -> None:
    print(f'Error: {message}', file=sys.stderr)
    sys.exit(1)


def read_versions_toml(project_dir: Path) -> dict[str, str]:
    """Read key = "value" pairs from gradle/libs.versions.toml."""
    toml_path = project_dir / 'gradle' / 'libs.versions.toml'
    if not toml_path.is_file():
        fail(f'Could not find versions catalog at {toml_path}')

    versions: dict[str, str] = {}
    pattern = re.compile(r'^\s*([A-Za-z0-9_-]+)\s*=\s*["\']([^"\']+)["\']')
    with toml_path.open('r', encoding='utf-8') as f:
        for line in f:
            match = pattern.match(line)
            if match:
                versions[match.group(1)] = match.group(2)
    return versions


def require_version(versions: dict[str, str], key: str) -> str:
    value = versions.get(key)
    if not value:
        fail(f'Key "{key}" not found in gradle/libs.versions.toml')
    return value


def extract_native_version(describe_output: str) -> str:
    m = re.search(r'v?(\d+)\.(\d+)\.(\d+)', describe_output)
    if not m:
        fail(f'Could not extract version from git describe output: {describe_output}')
    return f'{m.group(1)}.{m.group(2)}.{m.group(3)}'


def get_go_version(go_binary: str) -> str | None:
    try:
        output = subprocess.check_output(
            [go_binary, 'version'],
            stderr=subprocess.STDOUT,
            timeout=10,
            text=True,
        ).strip()
        parts = output.split()
        if len(parts) >= 3 and parts[2].startswith('go'):
            return parts[2][2:]
    except Exception:
        pass
    return None


def ensure_go(expected_version: str, prereq_dir: Path) -> str:
    """Return path to Go binary matching expected_version, building from source if needed."""
    exe_name = 'go.exe' if sys.platform == 'win32' else 'go'

    # 1. Check system Go
    system_go = shutil.which('go')
    if not system_go:
        fail('No system Go found on PATH (needed for build or bootstrap).')

    system_version = get_go_version(system_go)
    print(f'Required Go version: {expected_version}; system Go: {system_version} ({system_go})')
    if system_version == expected_version:
        return system_go

    # 2. Check previously built Go in prereq_dir
    go_build_dir = prereq_dir / 'go'
    built_go = go_build_dir / 'bin' / exe_name
    if built_go.is_file() and get_go_version(str(built_go)) == expected_version:
        print(f'Reusing previously built Go {expected_version} at: {built_go}')
        os.environ['PATH'] = str(built_go.parent) + os.pathsep + os.environ['PATH']
        os.environ['GOROOT'] = str(go_build_dir)
        return str(built_go)

    # 3. Build Go from source using system Go as bootstrap (F-Droid compatible)
    print(f'Building Go {expected_version} from source...')
    prereq_dir.mkdir(parents=True, exist_ok=True)

    go_source_url = f'https://github.com/golang/go/archive/go{expected_version}.tar.gz'
    go_source_tar = prereq_dir / f'go-source-{expected_version}.tar.gz'
    if not go_source_tar.is_file():
        print(f'Downloading Go source to: {go_source_tar}')
        urlretrieve(go_source_url, go_source_tar)

    go_extract_dir = prereq_dir / f'go-go{expected_version}'
    if not go_extract_dir.is_dir():
        print('Extracting Go source...')
        with tarfile.open(go_source_tar, 'r:gz') as tar:
            try:
                tar.extractall(prereq_dir, filter='data')
            except TypeError:
                tar.extractall(prereq_dir)

    if go_build_dir.is_dir():
        shutil.rmtree(go_build_dir)
    shutil.copytree(go_extract_dir, go_build_dir)

    build_env = os.environ.copy()
    bootstrap_root = Path(system_go).resolve().parent.parent
    if not (bootstrap_root / 'src' / 'encoding').is_dir():
        bootstrap_root = Path('/usr/lib/go')
    build_env['GOROOT_BOOTSTRAP'] = str(bootstrap_root)

    go_src_dir = go_build_dir / 'src'
    if sys.platform == 'win32':
        subprocess.check_call([str(go_src_dir / 'make.bat')], env=build_env, cwd=go_src_dir)
    else:
        make_bash = go_src_dir / 'make.bash'
        make_bash.chmod(0o755)
        subprocess.check_call(['bash', str(make_bash)], env=build_env, cwd=go_src_dir)

    if not built_go.is_file() or get_go_version(str(built_go)) != expected_version:
        fail(f'Built Go verification failed at {built_go}')

    os.environ['PATH'] = str(built_go.parent) + os.pathsep + os.environ['PATH']
    os.environ['GOROOT'] = str(go_build_dir)
    return str(built_go)


def get_ndk_home() -> Path:
    ndk_home = os.environ.get('ANDROID_NDK_HOME', '')
    if ndk_home:
        return Path(ndk_home)

    android_home = os.environ.get('ANDROID_HOME', '')
    ndk_version = os.environ.get('NDK_VERSION', '')
    if not android_home or not ndk_version:
        fail('ANDROID_NDK_HOME or (ANDROID_HOME and NDK_VERSION) must be defined.')

    resolved = Path(android_home) / 'ndk' / ndk_version
    os.environ['ANDROID_NDK_HOME'] = str(resolved)
    return resolved


def get_repository(git_bin: str, project_dir: Path) -> str:
    try:
        remote = subprocess.check_output(
            [git_bin, '-C', str(project_dir), 'remote', 'get-url', 'origin'],
            text=True,
        ).strip()
    except subprocess.CalledProcessError as e:
        fail(f'Cannot read git origin remote: {e}')

    m = re.search(r'[:/]([^/]+)/([^/]+?)(?:\.git)?$', remote)
    if not m:
        fail(f'Cannot parse owner/repo from remote: {remote}')
    return f'{m.group(1)}-{m.group(2)}'


def copy_prebuilt_android_libs(
        git_bin: str,
        syncthing_dir: Path,
        prereq_dir: Path,
        out_dir: Path,
) -> bool:
    try:
        commit = subprocess.check_output(
            [git_bin, '-C', str(syncthing_dir), 'rev-parse', 'HEAD'],
            text=True,
        ).strip()

        prebuilt_base = (
            prereq_dir / 'prebuilt-jnilibs'
            if platform.system() == 'Windows'
            else Path('/opt/syncthing-android-prereq/prebuilt-jnilibs')
        )
        prebuilt_dir = prebuilt_base / commit
        if not prebuilt_dir.is_dir():
            return False

        missing = [
            t['jni_dir']
            for t in BUILD_TARGETS
            if not (prebuilt_dir / t['jni_dir'] / FILENAME_ANDROID_BINARY).is_file()
        ]
        if missing:
            print(f'Prebuilt cache incomplete (missing: {", ".join(missing)}), building from scratch.')
            return False

        for t in BUILD_TARGETS:
            src_file = prebuilt_dir / t['jni_dir'] / FILENAME_ANDROID_BINARY
            dst_dir = out_dir / t['jni_dir']
            dst_dir.mkdir(parents=True, exist_ok=True)
            shutil.copy2(src_file, dst_dir / FILENAME_ANDROID_BINARY)
            print(f'Copied prebuilt library for {t["jni_dir"]}')

        return True
    except Exception as e:
        print(f'Prebuilt cache check failed ({e}), building from scratch.')
        return False


def get_syncthing_version(git_bin: str, syncthing_dir: Path) -> str:
    if FORCE_DISPLAY_SYNCTHING_VERSION:
        return FORCE_DISPLAY_SYNCTHING_VERSION.replace('rc', 'preview')

    subprocess.check_call([git_bin, '-C', str(syncthing_dir), 'fetch', '--tags'])
    raw = subprocess.check_output(
        [git_bin, '-C', str(syncthing_dir), 'describe', '--always'],
        text=True,
    ).strip()
    return raw.replace('rc', 'preview')


def build_host(go_bin: str, syncthing_dir: Path, out_dir: Path) -> None:
    exe_name = 'syncthing.exe' if platform.system() == 'Windows' else 'syncthing'
    env = os.environ.copy()
    env.update({
        'CGO_ENABLED': '0',
        'GO111MODULE': 'on',
        'GOFLAGS': '-buildvcs=false',
    })

    print('*** Building host Syncthing binary')
    subprocess.check_call([go_bin, 'mod', 'download'], env=env, cwd=syncthing_dir)
    subprocess.check_call([go_bin, 'run', 'build.go', '-no-upgrade', 'build'], env=env, cwd=syncthing_dir)

    built_artifact = syncthing_dir / exe_name
    if not built_artifact.is_file():
        fail(f'Expected host binary not found at {built_artifact}')

    out_dir.mkdir(parents=True, exist_ok=True)
    target_path = out_dir / exe_name
    if target_path.exists():
        target_path.unlink()
    shutil.move(str(built_artifact), str(target_path))
    print(f'*** Host binary ready at: {target_path}')


def build_android(
        go_bin: str,
        git_bin: str,
        module_dir: Path,
        project_dir: Path,
        syncthing_dir: Path,
        out_dir: Path,
        versions: dict[str, str],
) -> None:
    min_sdk = int(require_version(versions, 'min-sdk'))
    ndk_home = get_ndk_home()
    syncthing_version = get_syncthing_version(git_bin, syncthing_dir)

    # Verify native version matches app version
    native_ver = extract_native_version(syncthing_version)
    app_ver = '.'.join(require_version(versions, 'version-name').split('.')[:3])
    if native_ver != app_ver:
        fail(
            f'SyncthingNative version ({native_ver}) differs from App version ({app_ver}). '
            'Please update gradle/libs.versions.toml.'
        )

    repository = get_repository(git_bin, project_dir)
    print(f'Building Syncthing {syncthing_version} for Android (repo: {repository})')

    base_env = os.environ.copy()
    base_env.update({
        'BUILD_HOST': repository,
        'BUILD_USER': 'reproducible-build',
        'CGO_ENABLED': '1',
        'EXTRA_LDFLAGS': '-checklinkname=0',
        'GOFLAGS': '-buildvcs=false',
        'GOPATH': str(module_dir),
        'GO111MODULE': 'on',
        'SOURCE_DATE_EPOCH': '0',
        'STTRACE': '',
    })

    subprocess.check_call([go_bin, 'version'], env=base_env, cwd=syncthing_dir)
    subprocess.check_call([go_bin, 'mod', 'download'], env=base_env, cwd=syncthing_dir)

    platform_dir = PLATFORM_DIRS[platform.system()]
    for target in BUILD_TARGETS:
        print(f'\n*** Building for {target["arch"]}')
        cc = (
                ndk_home / 'toolchains' / 'llvm' / 'prebuilt' / platform_dir / 'bin'
                / target['cc'].format(min_sdk)
        )

        subprocess.check_call(
            [
                go_bin, 'run', 'build.go',
                '-goos', 'android',
                '-goarch', target['goarch'],
                '-cc', str(cc),
                '-version', syncthing_version,
                '-no-upgrade', 'build',
            ],
            env=base_env,
            cwd=syncthing_dir,
        )

        built_artifact = syncthing_dir / 'syncthing'
        target_dir = out_dir / target['jni_dir']
        target_dir.mkdir(parents=True, exist_ok=True)
        target_artifact = target_dir / FILENAME_ANDROID_BINARY
        if target_artifact.exists():
            target_artifact.unlink()
        shutil.move(str(built_artifact), str(target_artifact))
        print(f'*** Finished build for {target["arch"]}')


def main() -> None:
    if platform.system() not in PLATFORM_DIRS:
        fail(f'Unsupported platform {platform.system()}. Supported: {", ".join(PLATFORM_DIRS)}')

    parser = argparse.ArgumentParser(description='Build Syncthing native binaries')
    parser.add_argument('--target', choices=['android', 'host'], default='android')
    parser.add_argument('--out-dir', type=Path, required=True)
    args = parser.parse_args()

    module_dir = Path(__file__).resolve().parent
    project_dir = module_dir.parent
    syncthing_dir = module_dir / 'src' / 'github.com' / 'syncthing' / 'syncthing'
    prereq_dir = project_dir.parent / 'syncthing-android-prereq'

    git_bin = shutil.which('git')
    if not git_bin:
        fail('git is not available on PATH.')

    if args.target == 'android' and copy_prebuilt_android_libs(git_bin, syncthing_dir, prereq_dir, args.out_dir):
        print('Using prebuilt libraries, skipping native build.')
        return

    versions = read_versions_toml(project_dir)
    go_bin = ensure_go(require_version(versions, 'go_version'), prereq_dir)

    if args.target == 'host':
        build_host(go_bin, syncthing_dir, args.out_dir)
    else:
        build_android(go_bin, git_bin, module_dir, project_dir, syncthing_dir, args.out_dir, versions)

    print('All builds finished.')


if __name__ == '__main__':
    main()