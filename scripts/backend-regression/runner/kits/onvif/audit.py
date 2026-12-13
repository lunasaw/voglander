"""Check the candidate's SQLite WAL snapshot. Never modify the live database or model."""
import hashlib,json,os,pathlib,re,sqlite3,subprocess,sys,tempfile
name,stage=sys.argv[1:]
assert re.fullmatch(r'v4on-[a-f0-9]{12}',name) and stage in ('before','after','probe')
def docker(*args):return subprocess.check_output(['docker',*args])
assert docker('inspect','-f','{{.HostConfig.NetworkMode}}',name+'-net').strip()==b'none'
assert docker('inspect','-f','{{.HostConfig.NetworkMode}}',name).strip()==b'container:'+docker('inspect','-f','{{.Id}}',name+'-net').strip()
rows={}
with tempfile.TemporaryDirectory(dir='.') as p:
    docker('pause',name)
    try:
        for s in ('app.db','app.db-wal'):
            docker('cp',name+':/data/'+s,p+'/'+s)
    finally:docker('unpause',name)
    db=sqlite3.connect(p+'/app.db')
    assert db.execute('pragma integrity_check').fetchall()==[('ok',)]
    for table in ('tb_media_node','tb_device','tb_onvif_device','tb_onvif_credential_rule','tb_onvif_credential_trust','tb_device_channel','tb_stream_proxy'):
        cols=[r[1] for r in db.execute('pragma table_info('+table+')') if r[-1]]
        assert cols,table
        keys=db.execute('select '+','.join(cols)+' from '+table+' order by '+','.join(cols)).fetchall()
        rows[table]=dict(count=len(keys),sha256=hashlib.sha256(json.dumps(keys).encode()).hexdigest())
    orphans=db.execute('select count(*) from tb_onvif_credential_trust t where not exists (select 1 from tb_onvif_device d where d.id=t.camera_id)').fetchone()[0]
    db.close()
result=dict(integrity='ok',tables=rows,orphanTrust=orphans)
if stage=='after':
    before=json.loads(pathlib.Path('before.json').read_bytes())
    result.update(unexpected=[t for t in rows if rows[t]!=before['tables'][t]])
print(stage,{k:v['count'] for k,v in rows.items()},'orphanTrust',orphans)
if stage!='probe':pathlib.Path(stage+'.json').write_text(json.dumps(result,indent=2))
if stage=='after' and (result['unexpected'] or orphans):
    print('SQLite cleanup failed:',result['unexpected'])
    sys.exit(1)
