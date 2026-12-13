"""Insert and remove only this run's deterministic offline camera fixtures."""
import json,sqlite3,sys,os
from pathlib import Path
db=Path('/runtime/app.db')
assert db.exists() and Path('/runtime/.projection-only').read_text()==os.environ['ISOLATION_TAG']
# Docker Desktop may retain disabled kernel tunnel interfaces in network none.
for nic in Path('/sys/class/net').iterdir():
 if nic.name!='lo' and nic.is_dir():
  assert int((nic/'flags').read_text().strip(),16)&1==0, "a non-loopback interface is up"
assert not [line for line in Path('/proc/net/route').read_text().splitlines()[1:] if line.strip() and line.split()[0]!='lo']
assert not [line for line in Path('/proc/net/if_inet6').read_text().splitlines() if line.strip() and line.split()[-1]!='lo']
c=sqlite3.connect(db.as_uri()+'?mode=rw',uri=True,timeout=15)
A='34020000001320007801';B='34020000001320007802'
def counts():
 return {t:c.execute('select count(*) from '+t).fetchone()[0] for t in ['tb_user','tb_device','tb_device_position']}
file=Path('/runtime/home/.voglander/amap-settings')
initial={'tb_user':1,'tb_device':0,'tb_device_position':0}
if sys.argv[1]=='seed':
 assert counts()==initial and not file.exists()
 with c:
  c.executemany("""INSERT INTO tb_device (device_id,type,status,name,ip,port,server_ip)
  VALUES (?,1,0,?,?,5060,'127.0.0.1')""",[(A,'Synthetic Map A','192.0.2.11'),(B,'Synthetic Map B','192.0.2.12')])
  rows=[(A,'121.4001234','31.1905678','2025-01-01 00:00:00','2025-01-02 00:00:00'),
        (A,'121.4321234','31.2084567','2025-01-08 00:00:00','2025-01-09 00:00:00'),
        (A,'121.4099000','31.1870000','2025-01-03 00:00:00','2025-01-10 00:00:00'),
        (B,'0','0','2025-01-01 00:00:00','2025-01-02 00:00:00')]
  c.executemany('INSERT INTO tb_device_position(device_id,longitude,latitude,position_time,create_time) VALUES(?,?,?,?,?)',rows)
 assert counts()=={'tb_user':1,'tb_device':2,'tb_device_position':4}
 print(json.dumps(dict(counts=counts(),offline=True)))
elif sys.argv[1]=='clear':
 assert c.execute('select device_id,name from tb_device order by device_id').fetchall()==[(A,'Synthetic Map A'),(B,'Synthetic Map B')]
 assert counts()=={'tb_user':1,'tb_device':2,'tb_device_position':4}
 assert not file.with_name('amap-settings.route').exists()
 assert file.is_file() and not file.is_symlink()
 key,cipher=file.read_text().splitlines()
 assert key=='map_test_B' and len(cipher)>40
 assert all(os.environ[var] not in cipher for var in ['MAP_A','MAP_B','MAP_ROUTE'])
 with c:
  assert c.execute('delete from tb_device_position where device_id in (?,?)',(A,B)).rowcount==4
  assert c.execute('delete from tb_device where device_id in (?,?)',(A,B)).rowcount==2
 assert counts()==initial and c.execute('PRAGMA integrity_check').fetchone()==('ok',)
 file.unlink()
 assert not file.exists()
 print(json.dumps(dict(counts=counts(),integrity='ok',routeCleared=True,rotatedMapEncrypted=True,fixtureRemoved=True)))
else:raise ValueError()
c.close()
