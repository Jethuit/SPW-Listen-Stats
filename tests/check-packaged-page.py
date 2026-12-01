"""Render the statistics page using an extracted .spmod and the current SPW host."""

import argparse
import importlib.util
import os
from pathlib import Path
import subprocess
import tempfile
import zipfile

root = Path(__file__).resolve().parent.parent
spec = importlib.util.spec_from_file_location('builder', root / 'tools/build_plugin.py')
builder = importlib.util.module_from_spec(spec)
spec.loader.exec_module(builder)
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('package', type=Path)
args = parser.parse_args()

work = root / 'build/tests/packaged-page'
work.mkdir(parents=True, exist_ok=True)
jdk = builder.find_jdk()
java = jdk / 'bin/java.exe'
kotlin = builder.find_kotlinc().parent.parent / 'lib'
host = builder.ensure_host_jar(builder.DEFAULT_SPW_DIR)
with tempfile.TemporaryDirectory(dir=work) as directory:
    scratch = Path(directory)
    with zipfile.ZipFile(args.package) as archive:
        archive.extractall(scratch)
    # Match Workshop's packaged-library precedence so an incompatible bundled
    # component cannot be silently replaced by the host during the test.
    classpath = [scratch / 'classes', *sorted((scratch / 'lib').glob('*.jar')), host]
    fixture = scratch / 'fixtures'
    subprocess.run([java, '-cp', str(kotlin / '*'), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
        '-no-stdlib', '-classpath', os.pathsep.join(map(str, [kotlin / 'kotlin-stdlib.jar', *classpath])),
        f'-Xplugin={kotlin / "compose-compiler-plugin.jar"}', '-jvm-target', '25', '-d', fixture,
        root / 'tests/PackagedPageRegressionTest.kt'], check=True)
    environment = dict(os.environ, APPDATA=str(scratch / 'appdata'), LOCALAPPDATA=str(scratch / 'localappdata'))
    subprocess.run([java, '--enable-native-access=ALL-UNNAMED',
        f'-Dskiko.library.path={builder.DEFAULT_SPW_DIR / "app"}', f'-Djna.tmpdir={scratch}',
        '-cp', os.pathsep.join(map(str, [fixture, *classpath])), 'PackagedPageRegressionTestKt'],
        check=True, env=environment)
