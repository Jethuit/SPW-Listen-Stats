#!/usr/bin/env python3
"""Build the 听歌统计 .spmod package without Gradle.

The host installation ships its own fat jar (app/ffmpeg-x64.dll). The common
package compiles against the oldest local supported host API and runs against
the installed player's Kotlin, Compose and Workshop runtime. The JDK 25 and
Kotlin 2.4.20 toolchains are prepared by tools/prepare_toolchain.py.

Usage:
    python tools/build_plugin.py [--spw-dir PATH] [--install-root PATH]
"""

from __future__ import annotations

import argparse
import filecmp
import os
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
BUILD = ROOT / 'build'
TOOLS = BUILD / 'tools'
PLUGIN_SRC = ROOT / 'plugin' / 'src' / 'main' / 'kotlin'
RESOURCES = ROOT / 'plugin' / 'src' / 'main' / 'resources'
PLUGIN_ID = 'com.jethuit.spw.listenstats'
PLUGIN_VERSION = '0.5.5-dev.23'
PLUGIN_NAME = '听歌统计'
PACKAGE_FILENAME = f'SPW-Stats-v{PLUGIN_VERSION}.spmod'
PLUGIN_CLASS = 'com.jethuit.spw.listenstats.MainPlugin'
DEFAULT_SPW_DIR = Path(r'E:\SteamLibrary\steamapps\common\Salt Player for Windows')


def find_jdk() -> Path:
    for javac in sorted((TOOLS / 'jdk25').glob('*/bin/javac.exe')):
        return javac.parent.parent
    java_home = Path(os.environ.get('JAVA_HOME', ''))
    if java_home and (java_home / 'bin' / 'javac.exe').exists():
        return java_home
    raise SystemExit('JDK 25 not found; run tools/prepare_toolchain.py first')


def find_kotlinc() -> Path:
    candidate = TOOLS / 'kotlin' / 'kotlinc' / 'bin' / 'kotlinc.bat'
    if not candidate.exists():
        raise SystemExit('Kotlin compiler not found; run tools/prepare-toolchain.py first')
    return candidate


def ensure_host_jar(spw_dir: Path) -> Path:
    jar = TOOLS / 'spw-host.jar'
    source = spw_dir / 'app' / 'ffmpeg-x64.dll'
    if not source.exists():
        if not jar.exists():
            raise SystemExit(f'SPW payload not found: {source}')
        return jar
    if not jar.exists() or not filecmp.cmp(source, jar, shallow=False):
        TOOLS.mkdir(parents=True, exist_ok=True)
        print(f'copying host jar from {source}')
        shutil.copyfile(source, jar)
    return jar


def restore_compile_index(jdk: Path, kotlin_home: Path, host_jar: Path, index_jar: Path, index_classes: Path) -> None:
    # SPW strips some Kotlin package indexes while retaining class metadata.
    # Rebuild those indexes for compilation against the current host.
    index_classes.mkdir(parents=True, exist_ok=True)
    subprocess.run([str(jdk / 'bin' / 'javac.exe'), '-encoding', 'UTF-8',
                    '-cp', str(kotlin_home / 'lib' / '*'), '-d', str(index_classes),
                    str(ROOT / 'tools' / 'RestoreComposeIndex.java')], check=True)
    subprocess.run([str(jdk / 'bin' / 'java.exe'), '-cp',
                    str(index_classes) + os.pathsep + str(kotlin_home / 'lib' / '*'),
                    'RestoreComposeIndex', str(host_jar), str(index_jar)], check=True)


def prepare_compile_indexes(jdk: Path, kotlin_home: Path, host_jar: Path) -> tuple[Path, Path]:
    index_jar = TOOLS / 'spw-compose-compile-index.jar'
    restore_compile_index(jdk, kotlin_home, host_jar, index_jar, BUILD / 'host-index-tools')
    baseline = TOOLS / 'spw-host-1.19.0.jar'
    if baseline.is_file() and not baseline.samefile(host_jar):
        host_jar = baseline
        index_jar = TOOLS / 'spw-legacy-compose-compile-index.jar'
        restore_compile_index(jdk, kotlin_home, host_jar, index_jar, BUILD / 'host-index-tools')
    elif not baseline.is_file():
        with zipfile.ZipFile(host_jar) as archive:
            if 'com/moriafly/salt/ui/SaltTheme.class' in archive.namelist():
                raise SystemExit('Building against SPW 1.20 needs a local 1.19 baseline. '
                                 f'Use --spw-dir with a 1.19 installation or provide {baseline}.')
    return host_jar, index_jar


def compile_kotlin(jdk: Path, kotlinc: Path, host_jar: Path, output: Path) -> None:
    if output.exists():
        shutil.rmtree(output)
    output.mkdir(parents=True)
    sources = sorted(str(p) for p in PLUGIN_SRC.rglob('*.kt'))
    if not sources:
        raise SystemExit('no Kotlin sources found')
    kotlin_home = kotlinc.parent.parent
    host_jar, index_jar = prepare_compile_indexes(jdk, kotlin_home, host_jar)
    compose_plugin = kotlin_home / 'lib' / 'compose-compiler-plugin.jar'
    # Put the compiler's own stdlib first. The host jar also contains a Kotlin
    # stdlib, but compiling inline functions against it trips a compiler
    # inliner bug; the compiler stdlib has the same ABI at runtime.
    stdlib_jar = kotlin_home / 'lib' / 'kotlin-stdlib.jar'
    classpath = os.pathsep.join(map(str, [stdlib_jar, *lib_jars(), index_jar, host_jar]))
    # Invoke the compiler through java.exe: kotlinc.bat breaks when the
    # checkout path contains a space (this workspace is "E:\Code\spw status").
    command = [
        str(jdk / 'bin' / 'java.exe'),
        '-cp', str(kotlin_home / 'lib' / '*'),
        'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
        '-no-stdlib',
        '-classpath', classpath,
        f'-Xplugin={compose_plugin}',
        '-jvm-target', '25',
        '-d', str(output),
        *sources,
    ]
    environment = os.environ.copy()
    environment['JAVA_HOME'] = str(jdk)
    print('compiling', len(sources), 'Kotlin files')
    completed = subprocess.run(command, env=environment, capture_output=True, text=True, encoding='utf-8', errors='replace')
    if completed.stdout.strip():
        print(completed.stdout)
    if completed.stderr.strip():
        print(completed.stderr, file=sys.stderr)
    if completed.returncode != 0:
        raise SystemExit('kotlinc failed')
    copy_resources(output)


def copy_resources(output: Path) -> None:
    for resource in RESOURCES.rglob('*'):
        if resource.is_file():
            target = output / resource.relative_to(RESOURCES)
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(resource, target)


def manifest_text() -> str:
    entries = [
        ('Manifest-Version', '1.0'),
        ('Plugin-Class', PLUGIN_CLASS),
        ('Plugin-Id', PLUGIN_ID),
        ('Plugin-Version', PLUGIN_VERSION),
        ('Plugin-Provider', 'Jethuit'),
        ('Plugin-Name', PLUGIN_NAME),
        ('Plugin-Description', 'Salt Player for Windows 的听歌时长、年度足迹与歌曲排行统计'),
        ('Plugin-Has-Config', 'true'),
        ('Plugin-Open-Source-Url', 'https://github.com/Jethuit/SPW-Listen-Stats'),
        ('Plugin-Permissions', 'library-read,class-transform'),
    ]
    lines: list[str] = []
    for key, value in entries:
        raw = f'{key}: {value}'
        # Count encoded bytes, keeping UTF-8 characters intact. Continuations
        # include their leading space in the 70-byte budget (plus CRLF).
        line = ''
        size = 0
        for char in raw:
            width = len(char.encode('utf-8'))
            if size + width > 70:
                lines.append(line)
                line, size = ' ', 1
            line += char
            size += width
        lines.append(line)
    return '\r\n'.join(lines) + '\r\n\r\n'


def package(classes: Path, libraries: list[Path] | None = None) -> Path:
    output_dir = BUILD / 'libs'
    target = output_dir / PACKAGE_FILENAME
    if target.exists():
        raise SystemExit(f'Package already exists; use a new version instead of overwriting: {target}')
    if libraries is None:
        libraries = package_libraries()
    manifest = classes / 'META-INF' / 'MANIFEST.MF'
    manifest.parent.mkdir(parents=True, exist_ok=True)
    manifest.write_text(manifest_text(), encoding='utf-8', newline='')
    output_dir.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(target, 'x', zipfile.ZIP_DEFLATED) as archive:
        archive.writestr('META-INF/MANIFEST.MF', 'Manifest-Version: 1.0\r\n\r\n')
        for path in sorted(classes.rglob('*')):
            if path.is_file():
                archive.write(path, 'classes/' + path.relative_to(classes).as_posix())
        for jar in libraries:
            archive.write(jar, 'lib/' + jar.name)
    print('package', target, target.stat().st_size, 'bytes')
    return target


def saltui_jars() -> list[Path]:
    directory = TOOLS / 'saltui'
    if not directory.is_dir():
        raise SystemExit('missing SaltUI jars; run tools/prepare_toolchain.py')
    jars = sorted(directory.glob('*.jar'))
    if not jars:
        raise SystemExit('missing SaltUI jars; run tools/prepare_toolchain.py')
    return jars


def lib_jars() -> list[Path]:
    result = []
    sqlite_jar = TOOLS / 'sqlite-jdbc.jar'
    if sqlite_jar.exists():
        result.append(sqlite_jar)
    result.extend(saltui_jars())
    return result


def package_libraries(jdk: Path | None = None) -> list[Path]:
    libraries = lib_jars()
    salt_ui = next(path for path in libraries if path.name.startswith('salt-ui-desktop-'))
    destination = BUILD / 'patched-libs'
    destination.mkdir(parents=True, exist_ok=True)
    patched = destination / salt_ui.name
    java = (jdk or find_jdk()) / 'bin/java.exe'
    compiler = find_kotlinc().parent.parent / 'lib'
    with tempfile.TemporaryDirectory(dir=destination) as scratch:
        staged = Path(scratch) / salt_ui.name
        subprocess.run([java, '-cp', str(compiler / '*'), ROOT / 'tools/PatchSaltUiScroll.java',
                        salt_ui, staged], check=True)
        staged.replace(patched)
    return [patched if path == salt_ui else path for path in libraries]


def install_tree(classes: Path, libraries: list[Path]) -> Path:
    install = BUILD / 'install' / 'spw-listen-stats'
    if install.exists():
        shutil.rmtree(install)
    shutil.copytree(classes, install / 'classes')
    if libraries:
        library = install / 'lib'
        library.mkdir(parents=True, exist_ok=True)
        for jar in libraries:
            shutil.copyfile(jar, library / jar.name)
    return install


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument('--spw-dir', type=Path, default=DEFAULT_SPW_DIR)
    parser.add_argument('--jdk', type=Path, default=None,
                        help='override JDK directory used to run RestoreComposeIndex, kotlinc and PatchSaltUiScroll')
    parser.add_argument('--install-root', type=Path, default=None,
                        help='copy the unpacked plugin into this PF4J plugins directory')
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--prepare-gradle-host', action='store_true',
                      help='prepare the host artifacts for Gradle without compiling Kotlin or packaging')
    mode.add_argument('--precompiled-classes', type=Path,
                      help='package Gradle-compiled classes and the regular plugin resources')
    args = parser.parse_args()

    jdk = args.jdk if args.jdk is not None else find_jdk()
    if args.prepare_gradle_host:
        prepare_compile_indexes(jdk, find_kotlinc().parent.parent, ensure_host_jar(args.spw_dir))
        return
    if args.precompiled_classes is not None:
        main_class = args.precompiled_classes / (PLUGIN_CLASS.replace('.', '/') + '.class')
        if not main_class.is_file():
            raise SystemExit(f'Compiled plugin class missing: {main_class}')
        with tempfile.TemporaryDirectory(dir=BUILD, prefix='gradle-package-') as scratch:
            classes = Path(scratch) / 'classes'
            shutil.copytree(args.precompiled_classes, classes)
            copy_resources(classes)
            finish_package(jdk, classes, args.install_root)
        return
    classes = BUILD / 'plugin-classes'
    compile_kotlin(jdk, find_kotlinc(), ensure_host_jar(args.spw_dir), classes)
    finish_package(jdk, classes, args.install_root)


def finish_package(jdk: Path, classes: Path, install_root: Path | None) -> None:
    libraries = package_libraries(jdk)
    package_path = package(classes, libraries)
    install = install_tree(classes, libraries)
    if install_root:
        target = install_root / 'spw-listen-stats'
        if target.exists():
            shutil.rmtree(target)
        shutil.copytree(install, target)
        print('installed to', target)
    print('done', package_path)


if __name__ == '__main__':
    main()
