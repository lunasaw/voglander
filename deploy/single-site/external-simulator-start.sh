#!/bin/sh
set -eu
# The pinned simulator only accepts IPv4 loopback peers. Fail closed on a
# different address, rather than suggesting that an override will be honored.
upstream=${DEVICE_SIMULATOR_UPSTREAM:-127.0.0.1}
if [ "$upstream" != 127.0.0.1 ]; then
    printf '%s\n' 'External simulator only supports Voglander at 127.0.0.1 in the shared Compose namespace.' >&2
    exit 2
fi
exec java -jar /opt/external-simulator/device-simulator.jar "$@"
