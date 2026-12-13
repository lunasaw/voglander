import sys,subprocess,sqlite3,tempfile,json,pathlib,hashlib
name,stage=sys.argv[1:]
assert name.startswith("vog218-v4-")
def docker(*args):
    return subprocess.check_output(['docker',*args],stderr=subprocess.STDOUT)
out={}
with tempfile.TemporaryDirectory() as tmp:
    docker('pause',name)
    try:
        for f in ('app.db','app.db-wal'):
            docker('cp',name+':/runtime/'+f,tmp+'/'+f)
    finally:
        docker('unpause',name)
    conn=sqlite3.connect(tmp+'/app.db')
    assert conn.execute('pragma integrity_check').fetchone()==('ok',)
    for t in ['tb_device','tb_device_channel','tb_cascade_platform','tb_cascade_channel','tb_dept','tb_user','tb_menu','tb_role','tb_user_role','tb_role_menu','tb_stream_proxy','tb_push_proxy','tb_media_node']:
        keys=[i[1] for i in conn.execute('pragma table_info('+t+')') if i[-1]]
        assert keys,t
        ids=conn.execute('select '+','.join(keys)+' from '+t+' order by '+','.join(keys)).fetchall()
        out[t]=[len(ids),hashlib.sha256(repr(ids).encode()).hexdigest()]
    out['active_rules']=conn.execute('select count(*) from tb_image_collection_region_rule where enabled=1').fetchone()[0]
    out['disabled_qa']=conn.execute("select count(*) from tb_image_collection_region_rule where enabled=0 and task_name like 'QA-%' and interval_seconds=3600").fetchone()[0]
    conn.close()
if stage=='before':
    pathlib.Path('before.json').write_text(json.dumps(out))
else:
    expected=json.load(open('before.json'))
    expected['disabled_qa']+=1
    diff={k:[expected[k],v] for k,v in out.items() if v!=expected[k]}
    result=dict(integrity='ok',actual=out,unexpected=diff)
    pathlib.Path('db-check.json').write_text(json.dumps(result,indent=2))
    print('DB differences',list(diff))
    assert not diff
