"""Canonical request fingerprints of the sanitized Apifox export, including all tests."""
import json, hashlib

def fingerprint(step):
    q=step['request']
    # The two representations differ only in header capitalization, editor metadata and names.
    headers=sorted((x['key'].lower(),x['value']) for x in q.get('header',[]) if not x.get('disabled'))
    b=q.get('body') or {}
    kind=b.get('mode')
    if kind=='formdata':
        content=[(p['key'],'file' if p['type']=='file' else 'text',p['src'] if p['type']=='file' else p['value']) for p in b['formdata'] if not p.get('disabled')]
    elif kind=='raw':
        content=b['raw']
    elif kind is None:
        content=None
    else:
        raise ValueError('unknown body')
    scripts=[(ev['listen'],ev['script']['exec']) for ev in step['event']]
    value=[q['method'],q['url'],headers,kind,content,scripts]
    return hashlib.sha256(json.dumps(value,ensure_ascii=False,separators=(',',':')).encode()).hexdigest()
