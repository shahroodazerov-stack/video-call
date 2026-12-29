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


def latency_groups(events, rotation):
    """All 32 assigned slots, including those not submitted after an earlier failure."""
    from paired import workload
    from verify import percentile, LIMIT
    from collections import defaultdict
    import math

    phases = defaultdict(dict)
    for row in events:
        if 'index' in row:
            phases[row['index']][row['event']] = row
    groups = defaultdict(list)
    for i,(sender,lang,_) in enumerate(workload(rotation)):
        seen = phases[i]
        tx,commit,display = (seen.get(k) for k in ('submit','commit','shown'))
        reason = 'unsubmitted'
        latency = math.inf
        if tx:
            reason = 'no_commit'
            if (tx['sender'],tx['language']) != (sender,lang):
                reason = 'wrong_assignment'
            elif commit and not commit['matching']:
                reason = 'mismatch'
            elif commit and display and tx['at_ms'] <= commit['at_ms'] <= display['at_ms']:
                latency = display['at_ms']-tx['at_ms']
                reason = 'shown' if latency<=LIMIT['delivery'] else 'late'
            elif commit:
                reason = 'no_display'
        direction = 'AB'[sender]
        kind = 'checkin' if lang=='checkin' else 'text'
        for key in {'all',direction,lang,kind,direction+'/'+lang,direction+'/'+kind}:
            groups[key].append((latency,reason))
    result = {}
    for name, rows in groups.items():
        values = [x for x,_ in rows]
        def rank(p):
            value = percentile(values,p)
            return value if math.isfinite(value) else 'infinite'
        result[name] = dict(expected=len(rows), outcomes=dict(Counter(r for _,r in rows)),
                            median_ms=rank(.5), p95_ms=rank(.95), worst_ms=rank(1))
    return result


def peak_offered(trace, queue):
    """Highest packet and byte counts offered in any half-open second, including drops."""
    events = sorted((e['arrival'], e['size']) for e in trace if e['token'][0] == queue)
    left = size = packets = volume = 0
    for right, (time_ns, length) in enumerate(events):
        size += length
        while time_ns - events[left][0] >= 1_000_000_000:
            size -= events[left][1]
            left += 1
        packets = max(packets, right - left + 1)
        volume = max(volume, size)
    return dict(packets=packets, bytes=volume)


def traffic_breakdown(trace, frames, displayed):
    """Offered IP bytes include drops and retransmissions, even on failed runs."""
    from collections import defaultdict
    flows = defaultdict(Counter)
    seen = set()
    offered = 0
    for row in sorted(trace, key=lambda x:x['arrival']):
        size = row['size']
        offered += size
        direction = 'up' if row['token'][0] == 320 else 'down'
        flow = row.get('flow', 0)
        stat = flows[f'{direction}/{flow}']
        stat['offered'] += size
        stat[row.get('tcp', 'unknown')] += size
        if row.get('span'):
            key = (direction, flow, row['span'])
            if key in seen:
                stat['repeated_data'] += size
            seen.add(key)
    classes = defaultdict(Counter)
    for row in frames:
        stat = classes['{session}/{direction}/{kind}'.format(**row)]
        stat['protobuf_bytes'] += row['protobuf_bytes']
        stat['frames'] += 1
    return dict(ip_by_direction_flow=flows, gateway_by_session_direction_kind=classes,
                offered_ip_bytes=offered, offered_per_display=offered/displayed if displayed else None)


def transport_observation(events, packets, role):
    """A connector name and a UDP packet alone do not identify a negotiated H3 stream."""
    warm = [row.get('protocol') for row in events if row.get('event') == 'warmup']
    pair = warm[0] if len(warm) == 1 else None
    protocol = pair[role] if role in (0,1) and isinstance(pair,list) and len(pair)==2 else None
    counts = Counter((p.get('traffic'),p['token'][0]) for p in packets if p.get('cause')=='delivered')
    directions = {name:dict(up=counts[name,320],down=counts[name,321])
                  for name in ('gateway_tcp','gateway_udp')}
    return dict(warm_protocol=protocol, delivered_packets=directions,
                warm_h3_with_udp=protocol=='h3' and all(directions['gateway_udp'].values()))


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
    paths = [folder/name for name in ['ip.jsonl','boundary.json','mailbox.jsonl','frames.jsonl','setup.jsonl','progress.jsonl','summary.json','duration.ns']]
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
    report['transport'] = transport_observation(events, trace, meta.get('role'))
    report['traffic'] = traffic_breakdown(trace, lines(folder/'frames.jsonl'), len(delivered))
    report['peak_offered_one_second'] = {
        'up': peak_offered(trace, 320), 'down': peak_offered(trace, 321)
    }
    if expected==32 and 'rotation' in meta:
        report['assigned_latency'] = latency_groups(events,meta['rotation'])
    (folder/'attempt.json').write_text(json.dumps(report,sort_keys=True,indent=2))
    return report


if __name__=='__main__':
    print(json.dumps(record(Path(sys.argv[1]),int(sys.argv[2]),sys.argv[3]),sort_keys=True))
