"""Independent readbacks from the Spring applications, SQLite journals and node supervisors."""
import json
import time
import uuid
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from runtime import MANAGED, PARENT, context
from two_voglander import db, emit, media, until


def post(url, client, body, expected=200):
    request = Request(url, data=json.dumps(body).encode(), headers={'Content-Type': 'application/json'})
    try:
        with urlopen(request, context=context(client), timeout=6) as response:
            assert response.status == expected
            return json.load(response)
    except HTTPError as error:
        assert error.code == expected, (error.code, expected)


def challenge():
    return dict(nonce=str(uuid.uuid4()), issuedMs=time.time_ns() // 1_000_000)


def node(site, op='identity', leg=None, expected=200):
    body = dict(op=op, site=site.lane, node=site.node, **challenge())
    if leg:
        body.update({key: leg[key] for key in ('generation', 'attempt', 'owner', 'role', 'app', 'stream')})
    endpoint = f'https://127.0.0.1:{site.port}/v1/media'
    result = post(endpoint, site.lane, body, expected)
    if result:
        assert result['nonce'] == body['nonce'] and result['node'] == site.node and result['site'] == site.lane
    if op == 'identity':
        assert result['status'] == 'READY'
        post(endpoint, site.lane, body, 409)
        post(endpoint, site.peer, body, 403)
        emit('node', site=site.lane, authenticated=True, duplicateNonce=409, otherSite=403)
    return result


def read_pair(stream):
    members = {}
    for lane in ('upper', 'lower'):
        (row,) = db(lane, """SELECT attempt_id,leg,site_id,peer_id,owner_epoch,node_id,node_epoch,
                                    media_app,stream_id,lease_id
                            FROM tb_cascade_attempt_fence WHERE leg=? AND attempt_id=(
                                SELECT attempt_id FROM tb_cascade_media_pair WHERE upper_stream=? AND leg=?)""",
                    lane.upper(), stream, lane.upper())
        members[lane] = dict(zip(('attempt', 'role', 'site', 'peer', 'owner', 'node', 'generation', 'app',
                                  'stream', 'lease'), row))
    (invite,) = db('lower', """SELECT call_id,from_tag,platform_id,mapped_channel,destination_ip,
                                      destination_port,ssrc,sdp_sha256
                               FROM tb_cascade_media_pair WHERE upper_stream=? AND leg='LOWER'""", stream)
    members['invite'] = dict(zip(('callId', 'fromTag', 'platformId', 'channel', 'address', 'port', 'ssrc', 'sdpHash'),
                                  invite))
    top, bottom = members['upper'], members['lower']
    assert top['attempt'] == bottom['attempt'] and top['stream'] == stream
    assert top['site'] == bottom['peer'] == 'upper' and bottom['site'] == top['peer'] == 'lower'
    assert bottom['lease'] == 'managed:' + top['attempt'] and top['lease'] is None
    assert members['invite']['channel'] == MANAGED and members['invite']['platformId'] == PARENT
    assert db('lower', """SELECT 1 FROM tb_cascade_invite_ticket t JOIN tb_cascade_media_pair p
                           ON t.attempt_id=p.attempt_id AND t.invite_digest=p.invite_digest
                           WHERE t.attempt_id=? AND t.used_ms IS NOT NULL AND t.used_ms<=t.expires_ms""",
              top['attempt']) == [(1,)]
    return members


def pinned(lower, pair):
    leg = pair['lower']
    rows = [r for r in lower.api('/api/v1/media-orchestration/allocations') if r['leaseId'] == leg['lease']]
    assert len(rows) == 1 and rows[0]['nodeId'] == lower.node
    assert rows[0]['operation'] == 'GB_SEND+ONVIF_PULL'
    assert db('lower', """SELECT l.releasable_before,p.released,f.revision FROM tb_regional_media_lease l
                          JOIN tb_cascade_media_pair p ON l.lease_id=p.lease_id AND l.device_id=p.device_id
                              AND l.created_at=p.lease_created_at AND l.node_id=p.lower_node
                          JOIN tb_cascade_attempt_fence f ON f.lease_id=l.lease_id AND f.attempt_id=p.attempt_id
                          WHERE p.attempt_id=?""", leg['attempt']) == [(-1, 0, 0)]


def peer_checks(upper, lower, pair):
    path = '/internal/cascade/v1/attempts/' + pair['upper']['attempt']
    with urlopen(lower.root + path, context=context('upper'), timeout=5) as response:
        assert response.status == 200 and json.load(response)['registration'] == 'REGISTERED'
        assert response.headers['Cache-Control'] == 'no-store'
    duplicate = dict(version=1, sender='upper', audience='lower', pair=pair, **challenge())
    post(lower.root + path + '/prepare', 'upper', duplicate, 409)
    assert read_pair(pair['upper']['stream']) == pair
    pinned(lower, pair)
    emit('registration', status='REGISTERED', consumedTicket=409)
    endpoint = upper.root + path + '/proof'
    body = dict(version=1, sender='lower', audience='upper', pair=pair, **challenge())
    post(endpoint, None, body, 403)
    post(endpoint, 'upper', body, 403)
    proof = post(endpoint, 'lower', body)
    assert proof['status'] == 'PRESENT' and proof['nonce'] == body['nonce'] and proof['pair'] == pair
    post(endpoint, 'lower', body, 400)
    # A fresh request signed by the correct lab client must still match the entire registered pair.
    body['pair'] = dict(pair, upper=dict(pair['upper'], owner=str(uuid.uuid4())))
    body.update(challenge())
    post(endpoint, 'lower', body, 409)
    emit('peer', authenticated=True, missingCert=403, wrongCert=403, replay=400, wrongOwner=409)


def released(upper, lower, pair):
    leg = pair['lower']

    def observed():
        return db('lower', """SELECT p.released, f.revision, s.phase, s.revision, l.lease_id
                              FROM tb_cascade_media_pair p JOIN tb_cascade_attempt_fence f USING(attempt_id,leg)
                              JOIN tb_cascade_media_lifecycle s USING(attempt_id,leg)
                              LEFT JOIN tb_regional_media_lease l ON l.lease_id=p.lease_id
                              WHERE p.attempt_id=?""", leg['attempt']) == [(1, 1, 'EVIDENCE_PENDING', 2, None)]

    until(observed, 'exact lease not released', 24)
    assert all(row['leaseId'] != leg['lease'] for row in lower.api('/api/v1/media-orchestration/allocations'))
    for site in [upper, lower]:
        member = pair[site.lane]
        assert node(site, 'proof', member)['status'] == 'TERMINAL_ABSENT'
        assert not media(site.media, member['app'], member['stream'])
    node(upper, 'open', pair['upper'], 409)
    emit('released', attempt=leg['attempt'], bothTerminal=True, leaseAbsent=True, oldOpen=409)
