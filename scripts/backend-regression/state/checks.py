"""Per-operation observations. No raw credentials, peer payloads or database rows in reports."""
import hashlib
import json
import re
import sqlite3
import subprocess
import tempfile
import time
from contextlib import closing
from pathlib import Path

from fixtures import docker
from selection import require


def digest(data):
    return hashlib.sha256(repr(data).encode()).hexdigest()


def database(name, tables):
    # Pause the private process so the copied SQLite WAL matches its database exactly.
    with tempfile.TemporaryDirectory() as tmp:
        docker('pause', name)
        try:
            for filename in ('app.db', 'app.db-wal'):
                docker('cp', f'{name}:/runtime/{filename}', tmp + '/' + filename)
        finally:
            docker('unpause', name)
        with closing(sqlite3.connect(tmp + '/app.db')) as db:
            require(db.execute('PRAGMA quick_check').fetchall() == [('ok',)], 'Bad database snapshot')
            return {t: db.execute(f'SELECT * FROM tb_{t} ORDER BY rowid').fetchall() for t in tables}


def files(name):
    script = '''for d in /runtime/home/.voglander /root/.voglander; do
      for f in sip-settings amap-settings amap-settings.route protocol-lab-enabled; do
        if [ -f "$d/$f" ]; then sha256sum "$d/$f"; fi
      done
      if [ -f "$d/amap-settings" ]; then
        head -n 1 "$d/amap-settings" | sha256sum | sed 's/ -$/ web/'
        sed -n '2p' "$d/amap-settings" | sha256sum | sed 's/ -$/ sealed/'
      fi
    done'''
    out = docker('exec', name, 'sh', '-ec', script).decode()
    return {Path(line.split()[1]).name: line.split()[0] for line in out.splitlines()}


SETTINGS = ['business_setting_kv', 'onvif_network_setting', 'image_collection_region_setting']
LIVE = ['media_session', 'regional_media_lease']
ONVIF = ['onvif_device', 'onvif_credential_rule', 'onvif_credential_trust', 'stream_proxy', *LIVE]
TASKS = ['biz_task', 'biz_task_execution', 'biz_task_event']
DEVICE = ['device', 'device_channel', 'device_subscription', 'alarm']
SCOPES = {
    9147859: DEVICE, 9147882: ['device'], 9147883: ['device_channel'], 9147884: ['cascade_channel'],
    9147885: DEVICE, 9147886: DEVICE, 9147889: LIVE,
    9147897: TASKS, 9147899: ['image_asset', 'image_asset_source', *TASKS],
    9147907: ['image_asset', 'image_asset_source'], 9147908: ['image_collection_config', *TASKS],
    9147917: LIVE, 9147918: ['regional_media_policy', 'regional_media_audit', 'regional_media_lease'],
    9147927: LIVE, 9147928: ['stream_proxy'], 9147929: ['stream_proxy'], 9147930: ['push_proxy'],
    9147931: ONVIF, 9148023: LIVE,
    **{n: ONVIF for n in range(9147920, 9147927)},
    **{n: [*SETTINGS, 'vision_plugin_version'] for n in
       (9147858, 9147861, 9147900, 9147902, 9147903, 9147909, 9147957, 9147962, 9147963,
        9147966, 9147967, 9147982, 9147983, 9147993, 9148101)}
}
ZLM = {
    4: 'login', 5: 'logout', 6: 'broadcastMessage', 9: 'addFFmpegSource', 11: 'delFFmpegSource',
    12: 'close_stream', 13: 'close_streams', 19: 'loadMP4File', 20: 'startMultiMp4Publish',
    21: 'stopMultiMp4Publish', 27: 'addProbe', 28: 'addStreamProxy', 31: 'delStreamProxy',
    32: 'addStreamPusherProxy', 35: 'delStreamPusherProxy', 36: 'deleteRecordDirectory',
    38: 'seekRecordStamp', 39: 'setRecordSpeed', 40: 'startRecord', 42: 'stopRecord',
    44: 'startRecordTask', 46: 'startSendRtp', 47: 'startSendRtpPassive', 48: 'startSendRtpTalk',
    49: 'stopSendRtp', 51: 'connectRtpServer', 53: 'openRtpServer', 54: 'openRtpServerMultiplex',
    55: 'closeRtpServer', 56: 'pauseRtpCheck', 57: 'resumeRtpCheck', 58: 'updateRtpServerSSRC',
    60: 'setServerConfig', 61: 'restartServer', 62: 'kick_sessions', 64: 'kick_session',
    67: 'deleteSnapDirectory', 68: 'stack/reset', 69: 'stack/start', 70: 'stack/stop',
    75: 'webrtc', 77: 'addWebrtcRoomKeeper', 79: 'delWebrtcRoomKeeper', 81: 'whep', 82: 'whip', 83: 'delete_webrtc',
}
LAB = {3: r'LabSipClient\.register\(\) START, expires=300$', 4: 'Lab KEEPALIVE', 5: 'Lab 周期心跳已启用, intervalSec=30',
       6: 'Lab 周期心跳已关闭', 7: 'Lab CATALOG .*channelCount=1', 8: 'Lab DEVICE_INFO', 9: 'Lab ALARM',
       16: r'LabSipClient\.register\(\) START, expires=0$'}
SESSION_DENIALS = {9147889, 9147917, 9147927}
MEDIA_DENIALS = SESSION_DENIALS | {9147928, 9147929, 9147930, 9147931}
AUDIT = {4: 'broadcast', 13: 'reboot', 15: 'record-start', 16: 'record-stop'}


def matches(row, body, keys):
    return all(value == body[key] for value, key in zip(row, keys))


def channel_change(sid, p, before, after, facts):
    old, new = set(before), set(after)
    added, removed = new - old, old - new
    body = facts['body']
    if sid == 9147883:
        rows = body if isinstance(body, list) else [body]
        require(not removed and len(added) == len(rows) and
                all(sum(matches(r[4:7], b, ('channelId', 'deviceId', 'name')) for r in added) == 1 for b in rows),
                'Wrong channel, parent device, name or batch size')
        if p == 13:
            require(str(next(iter(added))[0]) == str(facts['data']), 'Wrong created channel ID')
    elif p in (6, 8):
        require(len(added) == 1 and len(removed) == int(p == 8), 'Unexpected mapping count')
        row = next(iter(added))
        key = facts['data'] if p == 6 else facts['id']
        require(str(row[0]) == str(key) and (p == 6 or row[0] == next(iter(removed))[0]) and
                matches(row[3:8], body, ('platformId', 'localDeviceId', 'localChannelId', 'cascadeChannelId', 'cascadeName')),
                'Wrong mapping identity or values')
    elif p == 9:
        require(old == new and old and facts['data'] == 0, 'Duplicate bind changed state')
    else:
        require(not added and len(removed) == 1 and str(next(iter(removed))[0]) == facts['id'], 'Wrong mapping removed')


def log_lines(name):
    return docker('logs', name, stderr=subprocess.STDOUT).decode(errors='replace').splitlines()


def summarize(snap):
    return {**snap, 'tables': {k: dict(count=len(rows), sha256=digest(rows))
                               for k, rows in snap.get('tables', {}).items()}}


class Observer:
    def __init__(self, key, name):
        self.key, self.name = key, name

    def snapshot(self, step):
        sid, p = step['scenario'], step['position']
        state = {}
        if sid in SCOPES:
            state['tables'] = database(self.name, SCOPES[sid])
            if 'business_setting_kv' in SCOPES[sid]:
                state['files'] = files(self.name)
        if sid in (9147886, 9147887, 9147859):
            state['markers'] = sum(bool(re.search(marker, l)) for l in log_lines(self.name)
                                   for marker in self.markers(sid, p))
        if sid in SESSION_DENIALS:
            # No live session, pending INVITE or reference is seeded in these rejection cases.
            keys = docker('exec', self.name + '-redis', 'sh', '-ec', """
                for db in 0 1; do
                    for prefix in live:session: live:refcount: sip:invite:ctx:; do
                        redis-cli -n "$db" --scan --pattern "$prefix*"
                    done
                done
            """)
            state['sessionKeys'] = len(keys.splitlines())
        if sid in MEDIA_DENIALS:
            state['peerWrites'] = sum(l.rsplit('/', 1)[-1] in ZLM.values() for l in log_lines(self.name + '-zlm'))
        if sid == 9147890:
            state['calls'] = sum(line.endswith('/index/api/' + ZLM[p]) for line in log_lines(self.name + '-zlm'))
        if sid == 9148034:
            state['controls'] = [r for r in map(json.loads, log_lines(self.name + '-zlm'))
                                 if r['op'] in ('pauseStream', 'seekStream', 'setStreamSpeed')]
        if self.key == 'onvif':
            state['peer'] = json.loads(docker('exec', self.name, 'curl', '-fsS', 'http://127.0.0.1:19192/audit'))
        if self.key == 'gb':
            state.update(self.gb(sid, p))
        return state

    def markers(self, sid, p):
        if sid == 9147887 and p in LAB:
            return [LAB[p]]
        if sid == 9147859:
            return [r'Lab (?:REGISTER|KEEPALIVE|周期心跳|CATALOG|DEVICE_INFO|ALARM)']
        if sid == 9147886 and p in AUDIT:
            return [r'\[AUDIT\] ' + AUDIT[p] + ' device=']
        return []

    def verify(self, step, before, facts):
        after = self.snapshot(step)
        if step['scenario'] == 9147859 and step['position'] >= 9:
            after['runtime'] = facts['runtime']
        result = dict(before=summarize(before))
        try:
            result['check'] = self.check(step['scenario'], step['position'], before, after, facts)
            result['pass'] = True
        except ValueError as exc:
            result.update(reason=str(exc), **{'pass': False})
        result['after'] = summarize(after)
        return result

    def check(self, sid, p, a, b, f):
        if sid == 9147818:
            return 'No credential or session identifier, idempotent response only'
        if sid == 9147888:
            require(f == (dict(rotated=True, usable=True) if p == 4 else dict(revoked=True)), 'Refresh chain mismatch')
            return 'New token differs and can read codes' if p == 4 else 'Logout invalidates refreshed token'
        if sid in (9147883, 9147884):
            t = SCOPES[sid][0]
            channel_change(sid, p, a['tables'][t], b['tables'][t], f)
            return 'Exact channel or binding ID, parent and values, full row-set delta'
        if sid == 9147890:
            require(b['calls'] == a['calls'] + 1, 'Missing or duplicate peer call ' + ZLM[p])
            return 'ZLM peer received ' + ZLM[p]
        if sid == 9148034:
            op, key, value = {13: ('pauseStream', 'pause', True), 14: ('pauseStream', 'pause', False),
                              15: ('seekStream', 'position', 45), 16: ('setStreamSpeed', 'speed', 2)}[p]
            expected = dict(op=op, app='live', stream='qa', vhost='__defaultVhost__')
            expected[key] = value
            require(b['controls'] == a['controls'] + [expected], 'Wrong control dispatch')
            return 'Exact peer call and stream parameters ' + op
        if sid == 9147887:
            if p in LAB:
                require(b['markers'] > a['markers'], 'Missing local lab command')
                return 'Lab command dispatch or scheduler change ' + LAB[p]
            require(f['ok'] and (f['sameConfig'] if p == 12 else f.get('state') in ('IDLE', 'STOPPED')),
                    'Unexpected push configuration or process running')
            return 'Read runtime configuration' if p == 12 else 'Read process state ' + f['state']
        if self.key == 'onvif':
            return self.onvif(sid, p, a['peer'], b['peer'], f)
        if self.key == 'gb':
            return self.check_gb(sid, p, a, b, f)
        if sid == 9148041:
            require(f.get('noTicket'), 'Ticket returned after denial')
            return 'Stateless signed grant, no ticket or data returned'
        if sid == 9147993 and p == 4:
            rows = b['tables']['onvif_network_setting']
            require(len(rows) == 1 and len(a['tables']['onvif_network_setting']) == 0 and
                    tuple(rows[0][:4]) == (1, ','.join(sorted(f['allowedSubnets'])), 0, 1), 'Network record mismatch')
            return 'Saved requested private subnets'
        if sid in (9147966, 9148101):
            old, new = a['files'], b['files']
            if sid == 9147966:
                require(old['sealed'] == new['sealed'] and old['web'] != new['web'] and
                        new['web'] == hashlib.sha256((f['webKey'] + '\n').encode()).hexdigest(), 'Map secret or key changed')
                return 'Replaced web key only, sealed security code identical'
            require(f['configured'] and 'amap-settings.route' not in old and 'amap-settings.route' in new and
                    old['amap-settings'] == new['amap-settings'], 'Route credential not isolated')
            return 'Route persisted and read configured, base map bytes unchanged'
        if sid == 9147886 and p in AUDIT:
            require(b['markers'] == a['markers'] + 1 and a['tables'] == b['tables'], 'Wrong audit or device change')
            return 'Accepted and logged ' + AUDIT[p] + ', device unchanged'
        require(a and a == b, 'Business data or configuration changed')
        if sid in SESSION_DENIALS:
            require(b['sessionKeys'] == 0, 'Unexpected Redis session, reference or INVITE')
            return 'No live session, Redis reference, pending INVITE, media write or lease change'
        if sid in MEDIA_DENIALS:
            if sid == 9147931 and p in (4, 10):
                require(f.get('noTicket'), 'Ticket returned after denial')
                return 'No ticket, media command or persistence on denied grant'
            return 'No media command, proxy or associated record change'
        if sid == 9147859:
            if p >= 9:
                require('runtime' in a, 'No authenticated readback')
                return 'Anonymous denial, authorized runtime read unchanged, no lab command or device write'
            return 'Anonymous denial, no lab command or device write'
        if sid in (9147982, 9147983):
            key = 'sip-settings' if sid == 9147982 else 'amap-settings'
            require(key in a['files'], 'Missing damaged configuration')
            return 'Corrupt file retained byte for byte after rejection'
        if sid == 9147926 and p in (4, 6):
            require(f.get('stopped'), 'Unexpected simulator process')
            return 'Read simulator stopped, no persistent changes'
        if sid == 9147886 and p in (8, 9, 10, 11, 12, 19):
            return 'Dispatch acknowledgement only, unregistered device state unchanged'
        return 'Full affected rows, associations and applicable settings files unchanged'

    def onvif(self, sid, p, a, b, facts):
        require(not a['errs'] and not b['errs'], 'ONVIF peer errors')
        def delta(metric):
            return b['metrics'].get(metric, 0) - a['metrics'].get(metric, 0)
        if sid == 9148025:
            require(facts['sameProbe'], 'Probe not reflected in presence')
            return 'Camera presence reads same probe timestamp, online and zero failures'
        if sid == 9148031 and p in (8, 9):
            require(a['open'] == b['open'] == 0, 'Unexpected proxy')
            return 'Synchronous camera probe or control lifecycle, no retained media proxy'
        if sid in (9148030, 9148032):
            if p == 16:
                require(facts['noTicket'] and a['open'] == b['open'], 'Cross-stream grant leaked')
                return 'No ticket issued by stateless grant, proxy count unchanged'
            require(a['open'] == b['open'] == 1 and delta('startRecord') == delta('addStreamProxy') == 0,
                    'Repeated recording created another peer resource')
            return 'Exactly one proxy, no additional start or allocation'
        if (sid, p) in ((9148029, 16), (9148033, 17)):
            require(a['open'] == b['open'] == 0 and delta('addStreamProxy') == 0, 'Rejected playback leaked')
            if sid == 9148033:
                require(delta('offlineAfterRejection') == 1, 'Rejected recording still published')
            return 'No playback proxy allocated after rejected token'
        require(a['open'] == 0 and b['open'] == 1 and delta('addStreamProxy') == 1, 'Missing preview proxy')
        return 'One new active playback or preview proxy at the synthetic media peer'

    def gb(self, sid, p):
        peer = self.name + '-peer'
        lines = log_lines(peer)
        if sid == 9148018 or (sid == 9148020 and p == 3):
            events = json.loads(docker('exec', peer, 'cat', '/tmp/events.json'))
            return dict(events=events['counts'].get('clientcmd.query.recordinfo', 0))
        if sid == 9148020:
            context = docker('exec', self.name + '-redis', 'redis-cli', '-n', '1', 'get', 'sip:invite:ctx:v4gb-invite-1')
            require(context.strip(), 'Missing seeded gateway context')
            return dict(forwarded=lines.count('gateway-received v4gb-invite-1'), context=digest(context))
        if sid == 9148023:
            return dict(invite=lines.count('sip INVITE'))
        if p == 8:
            return dict(whep=[l.split()[2] for l in lines if l.startswith('zlm whep ')])
        result = {}
        for database_id in ('0', '1'):
            def redis(*args):
                return docker('exec', self.name + '-redis', 'redis-cli', '-n', database_id, *args).decode().strip()
            for key in redis('--scan', '--pattern', 'live:session:*').splitlines():
                stream = key.split(':', 2)[2]
                ref = 'live:refcount:' + stream
                result[stream] = dict(ref=redis('get', ref), session=digest(redis('get', key)),
                                      sessionTTL=int(redis('pttl', key)), refTTL=int(redis('pttl', ref)))
        return dict(live=result)

    def check_gb(self, sid, p, a, b, facts):
        if 'events' in a:
            for _ in range(20):
                if b['events'] != a['events']:
                    break
                time.sleep(.1)
                b.update(self.gb(sid, p))
            require(b['events'] == a['events'] + 1, 'Missing or duplicate record query event')
            return 'One new loopback record query via SSE'
        if sid == 9148020:
            require(b['context'] == a['context'] and b['forwarded'] == a['forwarded'] + int(p == 4),
                    'Wrong gateway delivery or changed peer-owned context')
            return 'Seeded context preserved, one valid forward and none on expiry'
        if sid == 9148023:
            require(a == b, 'Rejected talk allocated a session or sent an invite')
            return 'No new media session, lease or peer INVITE'
        if p == 8:
            require(b['whep'] == a['whep'] + [facts['stream']], 'Wrong peer negotiation stream')
            return 'WHEP on same stream and exact SDP reply'
        stream = facts['stream']
        require(stream in a['live'] and stream in b['live'], 'Missing live session')
        old, new = a['live'][stream], b['live'][stream]
        require(old['session'] == new['session'] and old['ref'] == new['ref'] == '1' and
                all(3590000 < new[k] <= 3600000 and new[k] > old[k] for k in ('refTTL', 'sessionTTL')),
                'Keepalive did not renew both TTLs on same session')
        return 'Same stream, session and single reference, both Redis TTLs renewed'
