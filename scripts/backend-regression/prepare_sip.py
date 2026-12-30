"""Build the reviewed SIP SDK into the current CI job's private Maven repository."""
import os
from pathlib import Path
import subprocess
import tempfile
from xml.etree import ElementTree


# Central's 1.8.14 predates SubscriptionDialogs and the cascade interceptors.
# Remove the source build once a published SDK contains these APIs and stack cleanup.
REVISION = '714f46153acdd5b0da6151c24cc0d7f8cd76e0e1'
REPOSITORY = 'https://github.com/lunasaw/gb28181-proxy.git'
MODULES = ('sip-gateway/sip-gateway-bom', 'sip-gateway/sip-gateway-spring-boot-starter',
           'sip-gb28181/gb28181-client', 'sip-gb28181/gb28181-server')


def install(source, local):
    def run(*args):
        subprocess.run(args, cwd=source, check=True)

    run('git', 'init', '-q')
    run('git', 'fetch', '--depth=1', '--no-tags', REPOSITORY, REVISION)
    run('git', 'checkout', '-q', '--detach', 'FETCH_HEAD')
    if subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=source, text=True).strip() != REVISION:
        raise ValueError('Unexpected SIP SDK revision')
    sdk = ElementTree.parse(source / 'pom.xml').findtext('{*}version')
    properties = ElementTree.parse('pom.xml').find('{*}properties')
    if not sdk or any(properties.findtext('{*}' + key) != sdk
                      for key in ('gb28181-proxy.version', 'sip-gateway.version')):
        raise ValueError('Review the SIP SDK pin and backend versions together')
    run('mvn', '-B', '-ntp', '-P!ossrh', '-Dmaven.compiler.release=17',
        '-Dmaven.repo.local=' + str(local), '-Dmaven.javadoc.skip=true', '-DskipTests',
        '-pl', ','.join(MODULES), '-am', 'install')


def prepare_ci(local, runner, version):
    # Build the old SDK only until the separate POM change reaches dev.
    if version == '1.8.14':
        with tempfile.TemporaryDirectory(dir=runner) as work:
            install(Path(work), local)


if __name__ == '__main__':
    runner = Path(os.environ['RUNNER_TEMP']).resolve(strict=True)
    local = runner / 'voglander-maven'
    version = ElementTree.parse('pom.xml').findtext('{*}properties/{*}gb28181-proxy.version')
    prepare_ci(local, runner, version)
    with open(os.environ['GITHUB_ENV'], 'a') as output:
        print('MAVEN_OPTS=' + os.environ.get('MAVEN_OPTS', '') + ' -Dmaven.repo.local=' + str(local),
              file=output)
