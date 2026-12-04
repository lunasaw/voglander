"""Expand a real synthetic archive in a disposable COPY for pagination QA."""
import argparse
from datetime import datetime, timezone
from hashlib import sha256
import json
from pathlib import Path
import sqlite3

parser = argparse.ArgumentParser()
parser.add_argument('database_copy', type=Path)
args = parser.parse_args()
if not args.database_copy.is_file() or 'timeline-lab-' not in args.database_copy.parent.parent.name:
    parser.error('Pass a copied test database under timeline-lab-*/data, never a live database.')

with sqlite3.connect(args.database_copy) as db:
    task = db.execute("""SELECT task_id FROM tb_vision_observation
        GROUP BY task_id HAVING count(DISTINCT json_extract(event_json,'$.channelId'))=5 AND count(*)=5
        ORDER BY max(occurred_ms) DESC LIMIT 1""").fetchone()
    assert task, 'Need a seeded 5-camera synthetic archive'
    task_id, = task
    execution, at, sample = db.execute("""SELECT execution_id,occurred_ms,event_json FROM tb_vision_observation
        WHERE task_id=? ORDER BY occurred_ms DESC LIMIT 1""", (task_id,)).fetchone()
    event = json.loads(sample)
    assert event['clip'], 'Seed must reference its real original synthetic clip'
    for i in range(1, 201):
        ms = at + i * 1000
        event_id = sha256(f'timeline-lab:{task_id}:{i}'.encode()).hexdigest()
        row = dict(event, eventId=event_id, occurredAt=datetime.fromtimestamp(ms/1000, timezone.utc).isoformat())
        db.execute("""INSERT INTO tb_vision_observation(task_id,event_id,execution_id,occurred_ms,event_json)
                VALUES(?,?,?,?,?)""", (task_id, event_id, execution, ms, json.dumps(row)))
print(task_id)
