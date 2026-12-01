"""Render the statistics page using an extracted .spmod and the current SPW host."""

import argparse
import importlib.util
import os
from pathlib import Path
import subprocess
import tempfile
import xml.etree.ElementTree as ET
import zipfile

root = Path(__file__).resolve().parent.parent
spec = importlib.util.spec_from_file_location('builder', root / 'tools/build_plugin.py')
builder = importlib.util.module_from_spec(spec)
spec.loader.exec_module(builder)
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('package', type=Path)
parser.add_argument('--spw-dir', type=Path, default=builder.DEFAULT_SPW_DIR)
parser.add_argument('--host-jar', type=Path)
parser.add_argument('--host-version')
parser.add_argument('--expect-incompatible', action='store_true')
args = parser.parse_args()
if args.host_jar and not args.host_version:
    parser.error('--host-jar requires --host-version')

work = root / 'build/tests/packaged-page'
work.mkdir(parents=True, exist_ok=True)
jdk = builder.find_jdk()
java = jdk / 'bin/java.exe'
kotlin = builder.find_kotlinc().parent.parent / 'lib'
host = args.host_jar or builder.ensure_host_jar(args.spw_dir)
host_version = args.host_version or ET.parse(args.spw_dir / 'app/.jpackage.xml').getroot().findtext('app-version')
if not host_version:
    parser.error('SPW version could not be read from the host installation')
with tempfile.TemporaryDirectory(dir=work) as directory:
    scratch = Path(directory)
    with zipfile.ZipFile(args.package) as archive:
        archive.extractall(scratch)
    classpath = [scratch / 'classes', *sorted((scratch / 'lib').glob('*.jar')), host]
    fixture = scratch / 'fixtures'
    if not args.expect_incompatible:
        index = scratch / 'compose-compile-index.jar'
        builder.restore_compile_index(jdk, kotlin.parent, host, index, scratch / 'index-tools')
        subprocess.run([java, '-cp', str(kotlin / '*'), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
            '-no-stdlib', '-classpath', os.pathsep.join(map(str, [kotlin / 'kotlin-stdlib.jar', index, *classpath])),
            f'-Xplugin={kotlin / "compose-compiler-plugin.jar"}', '-jvm-target', '25', '-d', fixture,
            root / 'tests/PackagedPageRegressionTest.kt'], check=True)
    launcher = scratch / 'launcher'
    subprocess.run([jdk / 'bin/javac.exe', '-cp', host, '-d', launcher, root / 'tests/PackagedPageLauncher.java'], check=True)
    environment = dict(os.environ, APPDATA=str(scratch / 'appdata'), LOCALAPPDATA=str(scratch / 'localappdata'))
    subprocess.run([java, '-Dstdout.encoding=UTF-8', '-Dstderr.encoding=UTF-8', '--enable-native-access=ALL-UNNAMED',
        f'-Dskiko.library.path={args.spw_dir / "app"}', f'-Djna.tmpdir={scratch}',
        '-cp', os.pathsep.join(map(str, [launcher, host])), 'PackagedPageLauncher',
        scratch, fixture, host_version, str(args.expect_incompatible).lower()],
        check=True, env=environment)
