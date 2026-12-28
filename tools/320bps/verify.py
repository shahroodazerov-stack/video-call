"""Independent workload and latency audit. Never infer delivery from gateway acceptance."""
import hashlib
import json
import math
import re
import sys
from collections import Counter
from pathlib import Path
from boundary import verify_app
from link import CONTRACT as C, ROOT

DIGEST = '834095651d62ae2ceffaedcbc403836bd2ecc6a22a4b4ac5fd403be6bb00ed97'
LIMIT = C['limits_ms']


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def percentile(values, p):
    return sorted(values)[math.ceil(p * len(values)) - 1]


def audit_run(run, index, ids):
    rows = run['items']
    require(len(rows) == 32 and run['complete'] is True, 'truncated run')
    counts = Counter()
    samples = {'text': [], 'checkin': []}
    previous = 0
    for i, item in enumerate(rows):
        uid, lang, sender = item['id'], item['class'], item['sender']
        require(uid and uid not in ids, 'duplicate id')
        ids.add(uid)
        require(sender == 'AB'[i % 2] and item['recipient'] == 'BA'[i % 2], 'route')
        require(lang in ('en','fa','checkin'), 'class')
        counts[sender, lang, item['codepoints'] if lang != 'checkin' else None] += 1
        require(item['expected'] == item['visible'] == item['reopened'] and
                re.fullmatch('[0-9a-f]{64}', item['expected']), 'content')
        require(item['copies'] == 1 and item['recipient_receipt'] is True, 'copies/receipt')
        send, commit, shown, receipt = (item[k + '_ms'] for k in ('send', 'commit', 'shown', 'receipt'))
        require(all(type(t) is int for t in (send, commit, shown, receipt)), 'missing time')
        require(previous <= send <= commit <= shown and commit <= receipt <= run['end_ms'], 'timeline')
        require(send // 1000 % 60 == C['offset_s'][(i // 2 + index) % 4], 'cycle offset')
        previous = commit
        require(shown <= run['end_ms'] and shown - send <= LIMIT['delivery'] and
                receipt - send <= LIMIT['receipt'], 'late item')
        samples['checkin' if lang == 'checkin' else 'text'].append(shown - send)
    target = Counter((d, lang, n) for d in 'AB' for lang in ('en', 'fa', 'checkin')
                     for n in (C['each_direction'][lang] if lang != 'checkin' else [None] * 4))
    require(counts == target, 'workload')
    output = {}
    for kind, values in samples.items():
        p95 = percentile(values, .95)
        require(p95 <= LIMIT[kind + '_p95'], kind + ' p95')
        output[kind] = dict(count=len(values), median_ms=percentile(values, .5), p95_ms=p95, max_ms=max(values))
    return output


def audit(data, candidate):
    require(hashlib.sha256((ROOT / 'contract.json').read_bytes()).hexdigest() == DIGEST, 'contract changed')
    require(re.fullmatch('[0-9a-f]{40}', candidate) and data['candidate'] == candidate, 'stale revision')
    require(data['contract'] == DIGEST and data['base'] == C['base'], 'wrong inputs')
    require(len(data['runs']) == 8, 'missing run')
    ids, results, seeds = set(), [], set()
    for i, run in enumerate(data['runs']):
        role, seed = run['role'], run['seed']
        require(role == 'AB'[i // 4] and (role, seed) not in seeds, 'role/seed')
        seeds.add((role, seed))
        if i % 4 < 3:
            require(seed == C['fixed_seeds'][i % 4], 'fixed seed')
        else:
            require(type(seed) is int and seed not in C['fixed_seeds'] and
                    run['draw_ms'] > data['freeze_ms'], 'holdout')
        require(run['candidate'] == candidate and run['profile'] == 'S320', 'mixed runs')
        require(run['endpoints'] == ['emulator', 'emulator'], 'wrong layer')
        require(all(run['gates'][k] is True for k in C['gates']), 'open gate')
        for d in ('up', 'down'):
            require(0 < run[d + '_serialized_bits'] * 1000 <= 320 * run['end_ms'], 'rate')
        results.append(audit_run(run, i, ids))
    return results


def trace(rows, seed, duration_ns):
    """Only this fixed replay is eligible for S320 qualification."""
    return _replay(rows, seed, duration_ns, 60, 45, .25, True)


def companion_trace(rows, seed, duration_ns, profile):
    if profile == 'Short':
        return _replay(rows, seed, duration_ns, 315, 15, .25, False)
    # Independent constants in ns per IP byte and one-way propagation ns.
    diagnostic = {
        'Original2G': (60, 45, .25, 250000, 400000000),
        'Severe': (None, None, .30, 1000000, 750000000),
        'Extreme': (None, None, .35, 4000000, 1500000000),
        'Experimental': (None, None, .10, 250000000, 5000000000),
    }
    if profile in diagnostic:
        cycle, online, loss, cost, delay = diagnostic[profile]
        return _replay(rows, seed, duration_ns, cycle, online, loss, False, cost, delay)
    require(profile == 'Clean320','unknown companion link')
    return _replay(rows, seed, duration_ns, None, None, 0, False)


def _replay(rows, seed, duration_ns, cycle, online, loss, require_delivery, byte_ns=25000000, delay_ns=2500000000):
    import random
    from collections import deque
    result = {}
    require(type(duration_ns) is int and duration_ns > 0, 'duration')
    seen = set()
    for row in rows:
        token = tuple(row['token'])
        require(len(token) == 2 and token[0] in (320, 321) and token not in seen, 'packet identity')
        seen.add(token)
    for q, direction in [(320, 'up'), (321, 'down')]:
        events = sorted((e for e in rows if e['token'][0] == q), key=lambda e:e['arrival'])
        require(events, 'empty IP direction')
        rng = random.Random(f'{seed}/{direction}')
        queue = deque()
        used = charged = delivered = 0
        totals = Counter()
        for e in events:
            size, t, when = e['size'], e['arrival'], e['verdict']
            require(all(type(x) is int for x in (size, t, when)), 'invalid IP event')
            require(20 <= size <= 1500 and 0 <= t <= when <= duration_ns, 'IP bounds')
            cutoff = (t // (cycle*10**9) * cycle + online)*10**9 if cycle else float('inf')
            while queue and queue[0][0] <= t:
                used -= queue.popleft()[1]
            if t >= cutoff:
                cause = 'blackout'
            elif used + size > 4096:
                cause = 'overflow'
            else:
                start = queue[-1][0] if queue else t
                end = min(cutoff, start + size * byte_ns)
                due = end + delay_ns
                require((start, end, due) == (e['start'], e['end'], e['due']), 'serialization')
                queue.append((end, size))
                used += size
                charged += min(end, duration_ns) - min(start, duration_ns)
                if end > duration_ns:
                    cause = 'cancelled'
                elif end >= cutoff:
                    cause = 'blackout'
                elif rng.random() < loss:
                    cause = 'random'
                elif due >= cutoff and duration_ns >= cutoff:
                    cause = 'blackout'
                elif due > duration_ns:
                    cause = 'cancelled'
                else:
                    cause = 'delivered'
                earliest = {'cancelled': duration_ns, 'blackout': cutoff, 'random': end, 'delivered': due}[cause]
                require(when >= earliest, 'early packet')
                if cause == 'delivered':
                    require(when < cutoff and when - due < 200000000, 'blackout or timer drift')
                    delivered += size
            require(e['cause'] == cause, 'loss accounting')
            totals[cause] += size
        require((not require_delivery or delivered > 0) and charged <= duration_ns, 'no useful traffic or overspend')
        result[direction] = dict(service_ns=charged, bytes=dict(totals), packets=len(events))
    return result


def evidence(directory, entry):
    token = entry['sha256']
    require(re.fullmatch('[a-f0-9]{64}', token), 'invalid evidence digest')
    payload = (directory / token).read_bytes()
    require(payload and hashlib.sha256(payload).hexdigest() == token, 'artifact checksum')
    return payload


def qualify(data, candidate, directory):
    scores = audit(data, candidate)
    require(len({r['id'] for r in data['runs']})==8, 'duplicate run')
    require(len({r['seed'] for r in data['runs'][3::4]})==2, 'reused holdout')
    require(len({item['expected'] for r in data['runs'] for item in r['items']})==256, 'reused fixture')
    for run in data['runs']:
        for item in run['items']:
            require(item['send_ms']<=item['gateway_ms']<=item['commit_ms'], 'gateway timeline')
    for name in ('apk', 'gateway', 'harness', 'adapter'):
        evidence(directory, data[name])
    for i, run in enumerate(data['runs']):
        for name in ('apk', 'gateway', 'harness', 'adapter'):
            require(run[name] == data[name], 'binary drift')
        events = [json.loads(line) for line in evidence(directory, run['trace']).splitlines()]
        verify_app(json.loads(evidence(directory, run['boundary'])), events)
        require(len(events) == run['packet_count'], 'truncated trace')
        measured = trace(events, run['seed'], run['duration_ns'])
        require(run['end_ms'] == run['duration_ns']//1000000, 'duration drift')
        for d in ('up','down'):
            require(measured[d]['service_ns'] * 320 // 1000000000 == run[d+'_serialized_bits'], 'service totals')
        scores[i]['ip'] = measured
        for name in ('sender', 'recipient', 'gateway_log', 'reopened_log'):
            log = json.loads(evidence(directory, run[name]))
            require(log['candidate'] == candidate and log['run_id'] == run['id'], 'mixed logs')
            require(log['items'] == [{k:item[k] for k in fields} for item in run['items']
                                    for fields in [LOG_FIELDS[name]]], 'observation mismatch')
        for gate in C['gates']:
            report = json.loads(evidence(directory, run['reports'][gate]))
            require(report['gate'] == gate and report['candidate'] == candidate and
                    report['run_id'] == run['id'] and report['failures'] == [] and
                    report['attempted'] > 0 and report['passed'] == report['attempted'], 'gate report')
            if gate == 'cold':
                require(0 < report['both_ms'] <= LIMIT['cold_pair'] and
                        0 < report['receipts_ms'] <= LIMIT['cold_pair'] + LIMIT['cold_receipts_extra'], 'cold')
            if gate == 'backlog':
                require(report['unique'] == 20 and report['duplicates'] == 0 and report['media_digest_ok'] is True and
                        0 < report['urgent_ms'] <= LIMIT['urgent'] and 0 < report['last_ms'] <= LIMIT['backlog20'], 'backlog')
            if gate == 'offline':
                require(report['offline_ms'] >= LIMIT['outage'] and report['false_success'] == 0 and
                        report['recovered'] is True, 'offline')
            if gate == 'route_isolation':
                require(report['escaped_bytes'] == report['nearby_bytes'] == 0 and
                        report['boundary_packets'] == len(events), 'unshaped path')
            if gate == 'calibration':
                require(report['draws_per_direction'] >= 10000 and report['early_count'] == 0 and
                        report['serialization_ms'] == [10000,30000] and report['base_rtt_ms'] == 5000, 'calibration')
    return scores


LOG_FIELDS = {'sender': ('id','sender','send_ms','expected','receipt_ms','recipient_receipt'),
              'recipient': ('id','recipient','commit_ms','shown_ms','visible','copies'),
              'gateway_log': ('id','gateway_ms'), 'reopened_log': ('id','reopened')}


if __name__ == '__main__':
    try:
        path = Path(sys.argv[1])
        print(json.dumps(qualify(json.loads(path.read_bytes()), sys.argv[2], path.parent)))
    except (OSError, ValueError, KeyError, IndexError, TypeError) as exc:
        print('Rejected:', exc, file=sys.stderr)
        sys.exit(2)
