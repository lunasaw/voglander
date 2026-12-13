"""Seed only the per-run Docker volume and prove read-only access before removing synthetic rows."""
from pathlib import Path
import hashlib, http.client, json, os, sqlite3, struct, sys, zlib

root=Path('/runtime')
assert root.is_dir() and not root.is_symlink()
assert (root/'.edge-owner').read_text()==os.environ['ISOLATION_TAG']
for nic in Path('/sys/class/net').iterdir():
    if nic.name!='lo' and nic.is_dir():
        assert int((nic/'flags').read_text().strip(),16)&1==0
assert not [line for line in Path('/proc/net/route').read_text().splitlines()[1:] if line.strip() and line.split()[0]!='lo']
ipv6=Path('/proc/net/if_inet6')
assert not ipv6.exists() or all(line.split()[-1]=='lo' for line in ipv6.read_text().splitlines() if line.strip())
db=root/'app.db'
assert db.is_file() and not db.is_symlink()
c=sqlite3.connect(db.as_uri()+'?mode=rw',uri=True,timeout=20)
config=root/'home/.voglander/amap-settings'
account=root/'.edge-account'
seal=root/'.edge-snapshot'
objects=root/'objects/images/edge-private'
files=['positive.png','zero.png','conflict.png']
asset_specs=[
    ('edge-ready','AVAILABLE','positive.png',32),
    ('edge-zero','AVAILABLE','zero.png',0),
    ('edge-missing-object','AVAILABLE','missing.png',32),
    ('edge-conflict','DELETE_FAILED','conflict.png',32),
    ('edge-gone','DELETED','gone.png',32)]
def sha(data):
    return hashlib.sha256(data).hexdigest()
def pack(tag,data):
    return struct.pack('!I',len(data))+tag+data+struct.pack('!I',zlib.crc32(tag+data))
def png(r,g,b):
    return (b'\x89PNG\r\n\x1a\n'+pack(b'IHDR',struct.pack('!2I5B',32,24,8,2,0,0,0))+
        pack(b'IDAT',zlib.compress((b'\x00'+bytes([r,g,b])*32)*24))+pack(b'IEND',b''))
def content(name):
    return png(61,168,92) if name!='missing.png' else png(98,146,24)
def registry():
    return [list(row) for row in c.execute('select id,asset_id,status,width,height from tb_image_asset order by id')]
def snapshot():
    rows=c.execute('select * from tb_image_asset order by id').fetchall()
    filesums={p.name:sha(p.read_bytes()) for p in sorted(objects.iterdir()) if p.is_file() and not p.is_symlink()}
    return dict(primaryKeys=[r[0] for r in rows],allColumnsSHA256=sha(json.dumps(rows,separators=(',',':')).encode()),
        files=filesums)
def control():
    return dict(userIds=[r[0] for r in c.execute('select id from tb_user order by id')],
        roleRows=[list(r) for r in c.execute('select id,user_id,role_id from tb_user_role order by id')],
        relatedRows={t:c.execute('select count(*) from '+t).fetchone()[0] for t in ('tb_device','tb_device_position','tb_image_asset_source')})
def check_files():
    assert set(p.name for p in objects.iterdir())==set(files)
    for name in files:
        file=objects/name
        assert not file.is_symlink() and file.read_bytes()==content(name)
    assert not (objects/'missing.png').exists()
def auth_name():
    row=c.execute('select username from tb_user where id=1 and status=1').fetchone()
    assert row and row[0]
    return row[0]
def seed():
    before=control()
    assert before['userIds']==[1] and not any(before['relatedRows'].values())
    assert not registry() and not objects.exists() and not config.exists()
    assert not seal.exists() and not account.exists()
    assert (root/'objects').is_dir() and not (root/'objects').is_symlink()
    objects.mkdir(parents=True)
    for name in files:
        (objects/name).write_bytes(content(name))
    check_files()
    with c:
        for key,status,name,width in asset_specs:
            data=content(name)
            c.execute("""insert into tb_image_asset
                (asset_id,asset_name,status,storage_provider,storage_key,storage_node_id,
                 content_type,image_format,file_size,width,height,checksum,captured_at,ingested_at,
                 owner_type,owner_id,deleted_at,failure_code)
                values (?,?,?,'LOCAL',?,'edge-private','image/png','PNG',?,?,24,?,
                  current_timestamp,current_timestamp,'USER','1',
                  case when ?='DELETED' then current_timestamp else null end,
                  case when ?='DELETE_FAILED' then 'STORAGE_DELETE_FAILED' else null end)""",
                (key,key,status,'images/edge-private/'+name,len(data),width,sha(data),status,status))
    rows=registry()
    assert [r[1:] for r in rows]==[[key,status,width,24] for key,status,name,width in asset_specs]
    assert len({r[0] for r in rows})==5
    assert sha(content('missing.png'))!=sha(content('positive.png'))
    account.write_text(auth_name())
    seal.write_text(json.dumps(dict(control=before,snapshot=snapshot())))
    print(json.dumps(dict(isolated=True,assets=rows,imageRows=len(rows),objectCount=len(files),
        noMissingObject=True,independentChecksum=True,sharedPositiveAndZeroChecksum=True,snapshot=snapshot())))
def clear():
    initial=json.loads(seal.read_text())
    before=snapshot()
    assert control()==initial['control'] and auth_name()==account.read_text()
    assert before==initial['snapshot']
    check_files()
    assert config.is_file() and not config.is_symlink() and not config.with_name('amap-settings.route').exists()
    public,cipher=config.read_text().splitlines()
    assert public=='edge_map_test_A' and len(cipher)>40 and os.environ['MAP_A'] not in cipher
    digest=sha(config.read_bytes())
    with c:
        for pk,(key,*_) in zip(before['primaryKeys'],asset_specs,strict=True):
            assert c.execute('delete from tb_image_asset where id=? and asset_id=?',(pk,key)).rowcount==1
    for name in files:
        (objects/name).unlink()
    objects.rmdir()
    config.unlink()
    account.unlink()
    seal.unlink()
    assert not registry() and not objects.exists() and not config.exists()
    assert not [p for p in (root/'objects').rglob('*') if p.is_file()]
    assert control()==initial['control'] and c.execute('pragma integrity_check').fetchall()==[('ok',)]
    print(json.dumps(dict(userIdsAndRolesUnchanged=True,primaryKeysAndRowsUnchanged=True,
        snapshotBeforeRemoval=before,assetsRemoved=5,objectsRemoved=3,remainingAssets=0,remainingObjects=0,
        initialUserCount=1,remainingUserCount=1,configEncrypted=True,configSHA256=digest,
        mapFileRemoved=True,integrity='ok')))
def after():
    conn=http.client.HTTPConnection('127.0.0.1',19091,timeout=25)
    def request(method,path,status=200,body=None,token=None,code=0):
        headers={'Content-Type':'application/json'} if body else {}
        if token: headers['Authorization']='Bearer '+token
        conn.request(method,path,headers=headers,body=json.dumps(body) if body else None)
        resp=conn.getresponse()
        payload=resp.read()
        assert resp.status==status
        if code is None:
            assert payload==b''
            return None
        obj=json.loads(payload)
        assert obj['code']==code
        return obj.get('data')
    token=request('POST','/auth/login',body={'username':auth_name(),'password':os.environ['QA_PASSWORD']})['accessToken']
    try:
        assert request('GET','/business-settings/amap',token=token)==dict(webKey='',securityCodeConfigured=False,
            mapEnabled=True,ready=False,securityCodeUnreadable=False)
        request('GET','/_AMapService/v3/log/init',503,code=None)
        for key,*_ in asset_specs:
            request('GET','/api/v1/images/'+key+'/thumbnail?profile=table',404,token=token,code=710004)
    finally:
        request('POST','/auth/logout',token=token)
        conn.close()
    assert not registry() and not config.exists()
    assert c.execute('pragma integrity_check').fetchall()==[('ok',)]
    print(json.dumps(dict(settingsEmpty=True,proxyUnavailable=True,thumbnailAssetsNotFound=5,
        loggedOut=True,integrity='ok')))
try:
    {'seed':seed,'clear':clear,'after':after}[sys.argv[1]]()
finally:
    c.close()
