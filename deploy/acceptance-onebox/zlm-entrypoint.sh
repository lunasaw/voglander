#!/bin/sh
set -eu

# ZLM supplies the configured binary, source URL and destination as three arguments.
if [ "${1:-}" = '--snapshot' ]; then
  [ "$#" -eq 4 ] && [ "$2" = /usr/bin/ffmpeg ] && [ -n "$3" ] && [ -n "$4" ] || exit 2
  input=$3
  output=$4
  # HTTP-FLV and HLS over HTTP(S) cannot use FFmpeg's RTSP demuxer option.
  case "$input" in
    [hH][tT][tT][pP]://*|[hH][tT][tT][pP][sS]://*) set -- ;;
    *) set -- -rtsp_transport tcp ;;
  esac
  exec /usr/bin/ffmpeg -nostdin -loglevel error "$@" -analyzeduration 300000 -probesize 16384 \
    -i "$input" -y -f mjpeg -frames:v 1 -threads 1 -an "$output"
fi

case "${VOG_ZLM_SECRET}" in ''|*[!a-zA-Z0-9_-]*) echo 'Invalid media secret: use random hex' >&2; exit 2;; esac
case "${VOG_MEDIA_IP}" in ''|*[!0-9.]*) echo 'VOG_MEDIA_IP must be an IPv4 address' >&2; exit 2;; esac
server_id=${VOG_ZLM_SERVER_ID:-zlm-product}
hook_host=${VOG_ZLM_HOOK_HOST:-127.0.0.1}
rtc_port=${VOG_ZLM_RTC_PORT:-18000}
rtp_range=${VOG_ZLM_RTP_RANGE:-31000-31063}
case "$server_id" in zlm-product|zlm-shanghai) ;; *) echo 'Unknown managed media node' >&2; exit 2;; esac
case "$hook_host" in 127.0.0.1|media) ;; *) echo 'Invalid internal media callback host' >&2; exit 2;; esac
case "$rtc_port:$rtp_range" in
  18000:31000-31063|18001:31100-31163) ;;
  *) echo 'Unknown managed media port set' >&2; exit 2;;
esac
case "${VOG_ZLM_STOCK_KEEPALIVE:-false}" in
  true) keepalive_route=on_stock_server_keepalive; keepalive_interval=10.0 ;;
  false) keepalive_route=on_server_keepalive; keepalive_interval=30.0 ;;
  *) echo 'Invalid stock keepalive mode' >&2; exit 2;;
esac
sed -e "s/@KEEPALIVE_ROUTE@/$keepalive_route/g" -e "s/@KEEPALIVE_INTERVAL@/$keepalive_interval/g" \
  -e "s/@ZLM_SERVER_ID@/$server_id/g" -e "s/@HOOK_HOST@/$hook_host/g" \
  -e "s/@RTC_PORT@/$rtc_port/g" -e "s/@RTP_RANGE@/$rtp_range/g" -e "s/@MEDIA_IP@/${VOG_MEDIA_IP}/g" -e "s/@ZLM_SECRET@/${VOG_ZLM_SECRET}/g" \
  /product/zlm.ini >/tmp/voglander.ini
exec /opt/media/bin/MediaServer -c /tmp/voglander.ini -t "${VOG_ZLM_THREADS:-2}"
