"""Build this clean commit once. Do not accept a separately supplied JAR as candidate evidence."""
import os
from pathlib import Path
import subprocess

from fixtures import JDK, SUITE, docker
from verify_apifox import require, sha

ROOT = SUITE.parents[1]
SIMULATOR = '/root/.m2/repository/io/github/lunasaw/onvif-server/0.1.2/onvif-server-0.1.2.jar'
SIMULATOR_SHA = 'df7ca14226c71e1f47d6b5e86a950cdf86228f053800d426cf125e1a3b47bad1'


def git(*args):
    return subprocess.check_output(['git', *args], cwd=ROOT, text=True).strip()


def revision():
    require(not git('status', '--porcelain', '--untracked-files=all'), 'Require a clean candidate checkout')
    commit = git('rev-parse', 'HEAD')
    return dict(commit=commit, tree=git('rev-parse', commit + '^{tree}'))


def build(out, source):
    repo = Path(os.environ['VOG_MAVEN_REPOSITORY']).resolve(strict=True)
    require(repo.is_dir() and not any(c in str(repo) for c in ',:'), 'Expected offline Maven repository')
    jar = out / 'candidate.jar'
    container = docker('run', '--pull=never', '--detach', '--network', 'none', '--cpus', '3', '--memory', '2800m',
                       '--mount', f'type=bind,src={repo},dst=/root/.m2/repository,readonly', '--workdir', '/source',
                       '--env', 'MAVEN_OPTS=-Xmx910m -XX:TieredStopAtLevel=1 -XX:ActiveProcessorCount=3',
                       '--env', 'ONVIF_EVENT_TEST_SERVER_JAR=' + SIMULATOR, JDK, 'sleep', '1400').decode().strip()
    try:
        image, network = docker('inspect', '--format', '{{.Image}} {{.HostConfig.NetworkMode}}', container).split()
        require(network == b'none', 'Build must run offline')
        require(docker('exec', container, 'sha256sum', SIMULATOR).split()[0].decode() == SIMULATOR_SHA,
                'Unexpected ONVIF simulator')
        with subprocess.Popen(['git', 'archive', source['commit']], cwd=ROOT, stdout=subprocess.PIPE) as archive:
            subprocess.run(['docker', 'exec', '-i', container, 'tar', 'xf', '-'], stdin=archive.stdout,
                           check=True, timeout=180)
        require(archive.returncode == 0, 'Incomplete candidate archive')
        with (out / 'build.log').open('xb') as log:
            subprocess.run(['docker', 'exec', container, 'mvn', '-B', '-ntp', '-o',
                            '-P!ossrh,!backend-regression,onvif-lab', '-Donvif.ptz.simulator.jar=' + SIMULATOR,
                            '-Dmaven.javadoc.skip=true', '-Djacoco.skip=true', '-DskipTests',
                            '-pl', 'voglander-web', '-am', 'package'], stdout=log, stderr=subprocess.STDOUT,
                           check=True, timeout=1200)
        docker('cp', container + ':/source/voglander-web/target/voglander.jar', str(jar))
    finally:
        docker('rm', '-fv', container)
    jar.chmod(0o400)
    require(source == revision(), 'Candidate changed during build')
    return jar, dict(**source, builder=image.decode(), jar=sha(jar))


def verify_candidate(jar, receipt):
    require(not jar.is_symlink() and sha(jar) == receipt['jar'] and
            revision() == {k: receipt[k] for k in ('commit', 'tree')}, 'Mixed source or JAR')
