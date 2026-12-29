"""Summarize controller artifacts without awarding missing companion or route checks."""
from collections import Counter, defaultdict
import hashlib
import json
import sys
from pathlib import Path
from boundary import verify_app
from verify import percentile, require, trace, companion_trace, DIGEST, LIMIT


def stats(series):
    return dict(n=len(series), p50_ms=percentile(series, .5), p95_ms=percentile(series, .95), max_ms=max(series))


def read_jsonl(path):
    raw = path.read_bytes()
    require(raw.endswith(b'\n'), 'truncated event log')
    return [json.loads(line) for line in raw.splitlines()]


def score(folder, candidate):
    manifest = json.loads((folder/'s320/summary.json').read_bytes())
    require(manifest['contract'] == DIGEST and manifest['candidate'] == candidate, 'revision drift')
    require(manifest['reopened_both'] is True, 'missing restart')
    require(manifest.get('receipt_observer') == 2, 'missing concurrent receipt evidence')
    count = manifest['count']
    cold = manifest.get('cold',False)
    require(count in (2,32) and (not cold or count==2), 'unexpected denominator')
    events = read_jsonl(folder/'observations.jsonl')
    packets = read_jsonl(folder/'s320/ip.jsonl')
    verify_app(json.loads((folder/'s320/boundary.json').read_bytes()), packets)
    require(len(events) == count*2, 'missing observations')
    by_group = defaultdict(list)
    seen = set()
    ack = []
    failures = []
    previous = 0
    composition = Counter()
    for i, row in enumerate(events[:count]):
        confirm = events[count+i]
        require(i == row['index'] == confirm['index'] and row['sender'] == i%2, 'sequence')
        require(row['digest'] not in seen, 'duplicate')
        seen.add(row['digest'])
        require(previous <= row['send_ms'] <= row['observed_commit_ms'] <= row['shown_ms'], 'timeline')
        previous = row['observed_commit_ms']
        expected = [3,18,35,50][(i//2 + manifest['rotation'])%4]
        if not cold:
            require(row['send_ms']//1000%60 == expected, 'wrong send offset')
        else:
            require(row['shown_ms'] <= LIMIT['cold_pair'], 'late cold pair')
        latency = row['shown_ms']-row['send_ms']
        deadline = LIMIT['cold_pair'] + LIMIT['cold_receipts_extra'] - row['send_ms'] if cold else LIMIT['receipt']
        require(all(type(confirm.get(k)) is int and confirm[k] >= 0 for k in
                    ('receipt_ms','clicked_ms','observed_ms','device_ms')), 'missing receipt timestamps')
        upper = max(confirm['observed_ms'], confirm['clicked_ms'] + confirm['device_ms'])
        require(row['send_ms'] <= confirm['clicked_ms'] <= confirm['observed_ms'] and
                upper * 1000000 <= manifest['duration_ns'] and
                upper - row['send_ms'] == confirm['receipt_ms'] <= deadline, 'missing or late receipt')
        ack.append(confirm['receipt_ms'])
        lang = row['language']
        require(lang in ('en','fa','checkin'), 'language')
        kind = 'checkin' if lang=='checkin' else 'text'
        composition[i%2,lang,0 if kind=='checkin' else row['length']] += 1
        for group in {kind, lang, 'AB'[i%2], 'all', 'AB'[i%2]+'/'+lang}:
            by_group[group].append(latency)
        if not cold and latency > LIMIT['delivery']:
            failures.append(dict(index=i,reason='late'))
    if count == 32:
        for d in (0,1):
            for lang in ('en','fa'):
                for size in (32,64,100):
                    require(composition[d,lang,size] == 2, 'language/size count')
            require(composition[d,'checkin',0] == 4, 'check-in count')
        for kind in ('text','checkin'):
            if percentile(by_group[kind],.95) > LIMIT[kind+'_p95']:
                failures.append(dict(reason=kind+' p95'))
    profile = manifest.get('profile','S320')
    replay = trace(packets,manifest['seed'],manifest['duration_ns']) if profile == 'S320' else companion_trace(
        packets,manifest['seed'],manifest['duration_ns'],profile)
    return dict(layer='emulator', profile=profile, status='failed' if failures else 'diagnostic',
                candidate=candidate, seed=manifest['seed'], role=manifest['role'], failures=failures,
                by_group={k:stats(v) for k,v in by_group.items()}, receipt=stats(ack),
                ip=replay,
                artifacts={name:hashlib.sha256((folder/name).read_bytes()).hexdigest()
                           for name in ('s320/summary.json','s320/boundary.json','s320/ip.jsonl','observations.jsonl')})


if __name__ == '__main__':
    summary = score(Path(sys.argv[1]),sys.argv[2])
    print(json.dumps(summary,sort_keys=True))
    sys.exit(int(bool(summary['failures'])))
