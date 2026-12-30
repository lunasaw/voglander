#!/bin/bash
set -eu
umask 077
cd "$(dirname "$0")"
exec ./python/bin/python3.11 -I -B -u ./kit.py "$@"
