"""Check one .spmod against read-only SPW archives in isolated PF4J class loaders."""

import argparse
from dataclasses import dataclass
import importlib.util
import os
from pathlib import Path
import subprocess
import tempfile
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parent.parent
spec = importlib.util.spec_from_file_location('builder', ROOT / 'tools/build_plugin.py')
builder = importlib.util.module_from_spec(spec)
spec.loader.exec_module(builder)


@dataclass(frozen=True)
class Host:
    version: str
    archive: Path
    native_dir: Path


def installed_host(app: Path, version: str | None = None) -> Host:
    if not version:
        version = ET.parse(app / '.jpackage.xml').getroot().findtext('app-version')
    if not version:
        raise ValueError(f'SPW version is missing from {app / ".jpackage.xml"}')
    return Host(version, app / 'ffmpeg-x64.dll', app)


def archived_host(version: str, archive: Path, fallback_native: Path) -> Host:
    archive = archive.resolve()
    native = archive.parent if (archive.parent / 'skiko-windows-x64.dll').is_file() else fallback_native
    return Host(version, archive, native)


def local_archives(overrides: set[str]) -> list[tuple[str, Path]]:
    tools = ROOT / 'build/tools'
    legacy = tools / 'spw-host-1.19.0.jar'
    recent = tools / 'spw-host-1.19.3.jar'
    if not recent.is_file():
        recent = ROOT / 'build/tests/spw-1.20-research/spw-host-1.19.3.jar'
    if '1.19.3' not in overrides and not recent.is_file():
        print('SKIP SPW 1.19.3: supply its local archive via --host 1.19.3 ARCHIVE', flush=True)
        return [('1.19.0', legacy)]
    return [('1.19.0', legacy), ('1.19.3', recent)]


def check_host(package: Path, host: Host, jdk: Path, kotlin: Path, work: Path, incompatible: bool) -> None:
    print(f'=== SPW {host.version} {host.archive} ===', flush=True)
    java = jdk / 'bin/java.exe'
    with tempfile.TemporaryDirectory(dir=work) as directory:
        scratch = Path(directory)
        with zipfile.ZipFile(package) as archive:
            archive.extractall(scratch)
        classes = scratch / 'classes'
        classpath = [classes, *sorted((scratch / 'lib').glob('*.jar')), host.archive]
        fixture = scratch / 'fixtures'
        if not incompatible:
            index = scratch / 'compose-compile-index.jar'
            builder.restore_compile_index(jdk, kotlin.parent, host.archive, index, scratch / 'index-tools')
            subprocess.run([java, '-cp', str(kotlin / '*'), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
                '-no-stdlib', '-classpath', os.pathsep.join(map(str, [kotlin / 'kotlin-stdlib.jar', index, *classpath])),
                f'-Xplugin={kotlin / "compose-compiler-plugin.jar"}', f'-Xfriend-paths={classes}', '-jvm-target', '25',
                '-d', fixture, ROOT / 'tests/PackagedPageRegressionTest.kt'], check=True)
        launcher = scratch / 'launcher'
        subprocess.run([jdk / 'bin/javac.exe', '-cp', host.archive, '-d', launcher,
            ROOT / 'tests/PackagedPageLauncher.java'], check=True)
        environment = dict(os.environ, APPDATA=str(scratch / 'appdata'), LOCALAPPDATA=str(scratch / 'localappdata'))
        subprocess.run([java, '-Dstdout.encoding=UTF-8', '-Dstderr.encoding=UTF-8', '--enable-native-access=ALL-UNNAMED',
            f'-Dskiko.library.path={host.native_dir}', f'-Djna.tmpdir={scratch}', f'-Djava.io.tmpdir={scratch}',
            f'-Duser.home={scratch}', '-cp', os.pathsep.join(map(str, [launcher, host.archive])),
            'PackagedPageLauncher', scratch, fixture, host.version, str(incompatible).lower(), host.archive],
            cwd=scratch, check=True, env=environment)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('package', type=Path)
    parser.add_argument('--spw-dir', type=Path, default=builder.DEFAULT_SPW_DIR,
                        help='SPW installation used for the default archive and fallback Skiko library')
    parser.add_argument('--host-jar', type=Path)
    parser.add_argument('--host-version')
    parser.add_argument('--host', nargs=2, action='append', metavar=('VERSION', 'ARCHIVE'),
                        help='check an explicitly labeled local archive; repeat for multiple hosts')
    parser.add_argument('--matrix', action='store_true', help='check the installed host and known local 1.19 archives')
    parser.add_argument('--expect-incompatible', action='store_true')
    args = parser.parse_args()
    if args.host_jar and not args.host_version:
        parser.error('--host-jar requires --host-version')
    if (args.host or args.matrix) and (args.host_jar or args.host_version):
        parser.error('use --host VERSION ARCHIVE with --matrix or multiple archives')

    app = (args.spw_dir / 'app').resolve()
    try:
        hosts = [archived_host(version, Path(path), app) for version, path in (args.host or [])]
        if args.matrix:
            overrides = {host.version for host in hosts}
            installed = installed_host(app)
            defaults = [archived_host(version, path, app) for version, path in local_archives(overrides)]
            hosts = [host for host in [installed, *defaults] if host.version not in overrides] + hosts
        elif args.host_jar:
            hosts.append(archived_host(args.host_version, args.host_jar, app))
        elif not hosts:
            hosts.append(installed_host(app, args.host_version))
    except (OSError, ET.ParseError, ValueError) as error:
        parser.error(str(error))

    package = args.package.resolve()
    if not package.is_file():
        parser.error(f'plugin package is missing: {package}')
    unique_hosts = list(dict.fromkeys(hosts))
    for host in unique_hosts:
        if not host.archive.is_file():
            parser.error(f'SPW {host.version} archive is missing: {host.archive}')
    work = ROOT / 'build/tests/packaged-page'
    work.mkdir(parents=True, exist_ok=True)
    jdk = builder.find_jdk()
    kotlin = builder.find_kotlinc().parent.parent / 'lib'
    failed = []
    for host in unique_hosts:
        try:
            check_host(package, host, jdk, kotlin, work, args.expect_incompatible)
        except subprocess.CalledProcessError as error:
            print(f'FAIL SPW {host.version}: subprocess exited {error.returncode}', flush=True)
            failed.append(f'{host.version} ({host.archive})')
    if failed:
        raise SystemExit(f'Failed host contracts: {", ".join(failed)}')


if __name__ == '__main__':
    main()
