"""Recheck fixed-seed paired emulator evidence without assigning any companion credit."""
import hashlib
import json
from pathlib import Path
import re
import sys

from bundle import load, require_warm
from score import read_jsonl, score
from verify import C, DIGEST, LOG_FIELDS, ROOT, audit_run, require


def assignment(folder, candidate, rotation, ids):
    profile = folder / 's320'
    meta = load(profile / 'summary.json')
    progress = read_jsonl(profile / 'progress.jsonl')
    require(sum(row['event'] == 'armed' for row in progress) == 1, 'ambiguous assignment')
    require_warm(meta, progress[0], rotation)
    require(meta['duration_ns'] == int((profile / 'duration.ns').read_text()), 'duration drift')
    prov = load(folder / 'provenance.json')
    require(prov['contract'] == DIGEST and prov['base'] == C['base'], 'provenance')
    require(prov['candidate'] == candidate and prov['profile'] == 'S320', 'different build or profile')
    require(prov['endpoints'] == ['emulator', 'emulator'], 'wrong endpoints')
    require(prov['seed'] == meta['seed'] == C['fixed_seeds'][rotation % 4], 'wrong fixed seed')
    run = re.fullmatch(r'([0-9]+-[0-9]+)-warm-' + str(rotation), prov['id'])
    require(run is not None, 'wrong run identity')
    binaries = prov['binaries']
    require(set(binaries) == {'apk', 'gateway', 'adapter', 'harness'}, 'binary list')
    for item in binaries.values():
        require(re.fullmatch('[0-9a-f]{64}', item['sha256']), 'invalid binary digest')
    measured = score(folder, candidate)
    require(not measured['failures'], 'latency failure')
    logs = {}
    for name in LOG_FIELDS:
        log = load(folder / (name + '.json'))
        require(log['candidate'] == candidate and log['run_id'] == prov['id'], 'mixed observation')
        require(len(log['items']) == 32, 'partial log')
        logs[name] = log['items']
    mailbox = {}
    for event in read_jsonl(profile / 'mailbox.jsonl'):
        mailbox.setdefault(event['id'], event['gateway_ms'])
    observations = read_jsonl(folder / 'observations.jsonl')
    items = []
    for index, row in enumerate(observations[:32]):
        item = {'class': row['language'], 'codepoints': row['length']}
        for name, fields in LOG_FIELDS.items():
            entry = logs[name][index]
            require(set(entry) == set(fields) and item.get('id', entry['id']) == entry['id'], 'different ID')
            item.update(entry)
        require(mailbox.get(item['id']) == item['gateway_ms'], 'missing gateway event')
        require(item['send_ms'] <= item['gateway_ms'] <= item['commit_ms'], 'gateway timeline')
        require((item['expected'], item['send_ms'], item['commit_ms'], item['shown_ms']) ==
                (row['digest'], row['send_ms'], row['observed_commit_ms'], row['shown_ms']), 'controller mismatch')
        require(item['receipt_ms'] - item['send_ms'] == observations[32 + index]['receipt_ms'], 'receipt mismatch')
        items.append(item)
    result = audit_run(dict(items=items, complete=True, end_ms=meta['duration_ns'] // 1_000_000), rotation, ids)
    return run[1], binaries, dict(rotation=rotation, latency=result, receipt=measured['receipt'], ip=measured['ip'])


def paired(candidate, first, second, fixed=0):
    require(hashlib.sha256((ROOT / 'contract.json').read_bytes()).hexdigest() == DIGEST, 'contract changed')
    require(re.fullmatch('[0-9a-f]{40}', candidate) and fixed in range(3), 'candidate or fixed seed index')
    ids = set()
    a, hashes, left = assignment(first, candidate, fixed, ids)
    b, other, right = assignment(second, candidate, fixed + 4, ids)
    require(a == b and hashes == other, 'different attempts or binaries')
    return dict(scope='paired warm diagnostic only', candidate=candidate, attempt=a, binaries=hashes,
                seed=C['fixed_seeds'][fixed], roles=[left, right], distinct_ids=len(ids))


if __name__ == '__main__':
    print(json.dumps(paired(sys.argv[1], Path(sys.argv[2]), Path(sys.argv[3]),
                            int(sys.argv[4]) if len(sys.argv) > 4 else 0), indent=2))
