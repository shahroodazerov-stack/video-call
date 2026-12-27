"""Retain unscored attempts even when instrumentation or the transport failed."""
from collections import Counter
from pathlib import Path
import hashlib
import json
import os
import sys


def lines(path):
    if not path.is_file():
        return []
    return [json.loads(row) for row in path.read_bytes().splitlines()]


def record(root, expected, outcome):
    folder = root/'s320'
    folder.mkdir(exist_ok=True,parents=True)
    events = lines(folder/'progress.jsonl')
    meta = events[0] if events else {}
    counts = Counter(e['event'] for e in events)
    delivered = {e['index'] for e in events if e['event']=='shown'}
    confirmed = {e['index'] for e in events if e['event']=='confirmed'}
    trace = lines(folder/'ip.jsonl')
    totals = {}
    for q, direction in ((320,'up'),(321,'down')):
        sizes = Counter()
        for e in trace:
            if e['token'][0]==q:
                sizes[e['cause']] += e['size']
        totals[direction] = dict(sizes)
    paths = [folder/name for name in ['ip.jsonl','mailbox.jsonl','progress.jsonl','summary.json','duration.ns']]
    paths.extend([root/'observations.jsonl',root/'builds.sha256'])
    paths.extend(root/(name+'.json') for name in ('sender','gateway_log','recipient','reopened_log'))
    missing = sorted(set(range(expected))-delivered)
    failed = outcome!='success' or missing or confirmed!=set(range(expected)) or counts['confirmed']!=expected or not (folder/'summary.json').exists()
    report = dict(run_id=os.getenv('GITHUB_RUN_ID'), attempt=os.getenv('GITHUB_RUN_ATTEMPT'),
                  candidate=os.getenv('GITHUB_SHA'), assignment=meta, expected=expected, counts=dict(counts),
                  endpoint_types=['emulator']*2, status='failed' if failed else 'diagnostic',
                  step_outcome=outcome, missing=[dict(index=i,latency_ms=None) for i in missing],
                  unconfirmed=sorted(set(range(expected))-confirmed),
                  incomplete_latency='infinite' if missing else None, ip_bytes_by_verdict=totals,
                  artifacts={str(p.relative_to(root)):hashlib.sha256(p.read_bytes()).hexdigest()
                             for p in paths if p.is_file()})
    (folder/'attempt.json').write_text(json.dumps(report,sort_keys=True,indent=2))
    return report


if __name__=='__main__':
    print(json.dumps(record(Path(sys.argv[1]),int(sys.argv[2]),sys.argv[3]),sort_keys=True))
