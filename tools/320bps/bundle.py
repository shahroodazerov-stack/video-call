"""Assemble, cross-check and address independent evidence. Never synthesize missing observations."""
import hashlib
import json
from pathlib import Path
import sys
from score import score, read_jsonl
from verify import C, DIGEST, LOG_FIELDS, qualify, require


def load(path):
    return json.loads(path.read_bytes())


def add(path, dest):
    raw = path.read_bytes()
    require(raw and not path.is_symlink(), 'empty or linked artifact')
    digest = hashlib.sha256(raw).hexdigest()
    target = dest/digest
    if not target.exists():
        target.write_bytes(raw)
    return dict(sha256=digest)


def require_warm(meta, armed, rotation):
    require(meta.get('profile') == armed.get('profile') == 'S320', 'wrong impairment')
    require(armed.get('event') == 'armed', 'missing initial assignment')
    for name in ('cold','numeric_diagnostic','phrase_pilot','portal_probe_diagnostic'):
        require(meta.get(name) is False and armed.get(name) is False, 'diagnostic or missing '+name)
    for name in ('candidate','count','role','rotation','seed'):
        require(name in meta and meta[name] == armed.get(name), 'changed assignment '+name)
    require(meta['count']==32 and meta['rotation']==rotation and meta['role']==rotation//4, 'wrong workload')


def assemble(source, dest, candidate):
    freeze = load(source/'freeze.json')
    require(freeze['candidate']==candidate and freeze['contract']==DIGEST and freeze['base']==C['base'], 'freeze')
    dest.mkdir(parents=True,exist_ok=False)
    binaries = {name:add(source/name,dest) for name in ('apk','gateway','harness','adapter')}
    require(freeze['binaries']==binaries, 'freeze hashes')
    result = dict(candidate=candidate,contract=DIGEST,base=C['base'],freeze_ms=freeze['freeze_ms'],runs=[],**binaries)
    for i in range(8):
        folder = source/str(i)
        meta = load(folder/'s320/summary.json')
        progress = read_jsonl(folder/'s320/progress.jsonl')
        require(sum(row.get('event') == 'armed' for row in progress) == 1, 'ambiguous assignment')
        require_warm(meta, progress[0], i)
        measured = score(folder,candidate)
        require(not measured['failures'], 'failed latency')
        provenance = load(folder/'provenance.json')
        require(provenance['binaries']==binaries and provenance['candidate']==candidate and
                provenance['contract']==DIGEST and provenance['seed']==meta['seed'], 'mixed evidence')
        run = dict(id=provenance['id'],candidate=candidate,profile=provenance['profile'],
                   role='AB'[meta['role']],seed=meta['seed'],draw_ms=provenance['draw_ms'],
                   endpoints=provenance['endpoints'],duration_ns=meta['duration_ns'],
                   end_ms=meta['duration_ns']//1000000,items=[],gates={},reports={},**binaries)
        run['trace'] = add(folder/'s320/ip.jsonl',dest)
        run['boundary'] = add(folder/'s320/boundary.json',dest)
        run['packet_count'] = sum(d['packets'] for d in measured['ip'].values())
        for d,totals in measured['ip'].items():
            run[d+'_serialized_bits'] = totals['service_ns']*320//1000000000
        logs = {}
        for name in LOG_FIELDS:
            path = folder/(name+'.json')
            run[name] = add(path,dest)
            logs[name] = load(path)['items']
            require(len(logs[name])==32, 'observation denominator')
        observations = read_jsonl(folder/'observations.jsonl')
        for j,row in enumerate(observations[:32]):
            item = {'class':row['language'],'codepoints':row['length']}
            for name,fields in LOG_FIELDS.items():
                entry = logs[name][j]
                require(set(entry)==set(fields) and item.get('id',entry['id'])==entry['id'], 'log identity')
                item.update(entry)
            require(row['digest']==item['expected'] and item['send_ms']==row['send_ms'] and
                    item['shown_ms']==row['shown_ms'] and item['commit_ms']==row['observed_commit_ms'] and
                    item['receipt_ms']-item['send_ms']==observations[32+j]['receipt_ms'], 'controller mismatch')
            require(item['send_ms']<=item['gateway_ms']<=item['commit_ms'], 'gateway time')
            run['items'].append(item)
        for gate in C['gates']:
            path = folder/'reports'/(gate+'.json')
            run['reports'][gate] = add(path,dest)
            run['gates'][gate] = load(path)['failures']==[]
        run['complete'] = len(run['items'])==32
        result['runs'].append(run)
    scores = qualify(result,candidate,dest)
    (dest/'manifest.json').write_text(json.dumps(result,sort_keys=True,indent=2))
    return scores


if __name__=='__main__':
    print(json.dumps(assemble(Path(sys.argv[1]),Path(sys.argv[2]),sys.argv[3])))
