#!/bin/sh
set -eu
case "${VOG_ZLM_SECRET}" in ''|*[!a-zA-Z0-9_-]*) echo 'Invalid media secret: use random hex' >&2; exit 2;; esac
case "${VOG_MEDIA_IP}" in ''|*[!0-9.]*) echo 'VOG_MEDIA_IP must be an IPv4 address' >&2; exit 2;; esac
sed -e "s/@MEDIA_IP@/${VOG_MEDIA_IP}/g" -e "s/@ZLM_SECRET@/${VOG_ZLM_SECRET}/g" \
  /product/zlm.ini >/tmp/voglander.ini
exec /opt/media/bin/MediaServer -c /tmp/voglander.ini -t "${VOG_ZLM_THREADS:-2}"
