"""Independent workload and latency audit. Never infer delivery from gateway acceptance."""
import hashlib
import json
import math
import re
import sys
from collections import Counter
from pathlib import Path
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


if __name__ == '__main__':
    try:
        print(json.dumps(audit(json.loads(Path(sys.argv[1]).read_bytes()), sys.argv[2])))
        sys.exit('INCOMPLETE: independent packet, build and companion trace verification required')
    except (OSError, ValueError, KeyError, IndexError, TypeError) as exc:
        print('Rejected:', exc, file=sys.stderr)
        sys.exit(2)
