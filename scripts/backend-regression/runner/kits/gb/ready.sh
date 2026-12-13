#!/usr/bin/env bash
set -eu
for i in {1..300};do
  [[ "$(docker inspect -f '{{.State.Running}}' "$1")" == true ]] || exit 1
  if [[ $(docker exec "$1" curl -s --max-time 6 -o /dev/null -w '%{http_code}' http://127.0.0.1:19091/business-settings/gb28181-sip || true) == 403 ]];then echo "$1 ready";exit 0;fi
  sleep 1
done
exit 1
