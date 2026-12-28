"""Bind all matrix workers to one build before assigning any holdout seed."""
import hashlib
import json
import os
from pathlib import Path
import secrets
import sys
import time
from verify import C, DIGEST, ROOT, require


def profile():
    kind = os.environ.get('S320_KIND','warm')
    rates = {'original-warm':'Original2G', 'severe-warm':'Severe',
             'extreme-warm':'Extreme', 'experimental-warm':'Experimental'}
    if kind in rates:
        return rates[kind]
    if kind in ('short-warm','short-cold'):
        return 'Short'
    if kind in ('clean-warm','clean-cold'):
        return 'Clean320'
    require(kind in ('warm','cold','backlog'), 'unknown workload')
    return 'S320'


def identity():
    return '-'.join(os.environ[k] for k in ('GITHUB_RUN_ID','GITHUB_RUN_ATTEMPT','S320_KIND','S320_ROTATION'))


def binaries():
    entries = Path('binary.sha256').read_text().splitlines()
    names = ('apk','harness','gateway','adapter')
    result = {}
    for name,line in zip(names,entries,strict=True):
        digest,path = line.split(maxsplit=1)
        with Path(path).open('rb') as file:
            require(hashlib.file_digest(file,'sha256').hexdigest()==digest,'binary changed')
        result[name] = dict(sha256=digest)
    return result


def record():
    require(hashlib.sha256((ROOT/'contract.json').read_bytes()).hexdigest()==DIGEST,'contract changed')
    request = json.loads((ROOT/'qualification-request.json').read_bytes())
    return dict(candidate=os.environ['GITHUB_SHA'],contract=DIGEST,base=C['base'],binaries=binaries(),
                transport_build=request.get('transport','default'), contact_probes=request.get('contact_probes',False),
                records=request.get("records",False),native_ws=request.get('native_ws',False),
                adaptive_tls=request.get('adaptive_tls',False),
                native_tls_compiled=request.get('adaptive_tls',False) or request.get('native_ws',False))


def freeze():
    data = record()
    data['freeze_ms'] = time.time_ns()//1000000
    Path('freeze.json').write_text(json.dumps(data,sort_keys=True))


def assign(folder):
    frozen = json.loads(Path('freeze.json').read_bytes())
    when = frozen.pop('freeze_ms')
    data = record()
    require(data==frozen,'changed build')
    seed = int(os.environ['FIXED']) or 100000+secrets.randbits(48)
    draw = time.time_ns()//1000000
    require(draw>when,'assignment clock')
    data.update(id=identity(),profile=profile(),seed=seed,draw_ms=draw,endpoints=['emulator','emulator'])
    (folder/'provenance.json').write_text(json.dumps(data,sort_keys=True))
    print(seed)


if __name__=='__main__':
    if sys.argv[1]=='freeze':
        freeze()
    elif sys.argv[1]=='assign':
        assign(Path(sys.argv[2]))
    else:
        raise ValueError('unknown provenance action')
