"""A full qualification request always gets all eleven assignments."""
import json
from pathlib import Path
from link import CONTRACT


def assignments(mode):
    fixed = CONTRACT['fixed_seeds']
    warm = [dict(role=r,rotation=4*r+i,seed=seed)
            for r in range(2) for i,seed in enumerate([*fixed,0])]
    cold = [dict(role=r,rotation=4*r,seed=fixed[0],kind='cold') for r in range(2)]
    backlog = [dict(role=0,rotation=0,seed=fixed[0],kind='backlog')]
    if mode == 'progress-diagnostic':
        return [warm[1],warm[4],*backlog]
    if mode == 'stall-diagnostic':
        return [warm[2],warm[4]]
    if mode == 'warm-diagnostic':
        return [warm[0],warm[4]]
    if mode == 'restart-diagnostic':
        return cold+backlog
    if mode == 'recovery-diagnostic':
        return [warm[0],warm[4],*cold,*backlog]
    if mode == 'rate-diagnostic':
        return [dict(role=0,rotation=0,seed=fixed[0],kind=kind)
                for kind in ('original-warm','severe-warm','extreme-warm','experimental-warm')]
    if mode == 'contact-diagnostic':
        return [dict(role=0,rotation=0,seed=fixed[0],kind=kind)
                for kind in ('short-warm','short-cold','clean-warm','clean-cold')]
    if mode == 'backlog-diagnostic':
        return backlog
    if mode != 'full':
        raise ValueError('unknown matrix mode')
    return warm+cold+backlog


if __name__=='__main__':
    request = json.loads(Path(__file__).with_name('qualification-request.json').read_bytes())
    transport = request.get('transport', 'default')
    if transport not in ('default', 'quinn'):
        raise ValueError('unknown transport')
    probes = request.get('contact_probes', False)
    if type(probes) is not bool or (probes and transport != 'quinn'):
        raise ValueError('contact probes require the native transport')
    native_ws = request.get('native_ws', False)
    if type(native_ws) is not bool or (native_ws and (transport != 'quinn' or request.get('mode') not in ('restart-diagnostic', 'warm-diagnostic', 'backlog-diagnostic'))):
        raise ValueError('native TCP comparison requires a warm, restart or backlog diagnostic')
    adaptive = request.get('adaptive_tls', False)
    if type(adaptive) is not bool or (adaptive and (not probes or native_ws)):
        raise ValueError('adaptive TLS requires the native contact transport and excludes forced TCP')
    mode = request.get('mode', 'full')
    if adaptive and mode not in ('progress-diagnostic', 'stall-diagnostic', 'restart-diagnostic', 'backlog-diagnostic', 'recovery-diagnostic', 'warm-diagnostic', 'full'):
        raise ValueError('adaptive TLS requires a warm, restart, backlog, recovery or full matrix')
    print('adaptive_tls='+json.dumps(adaptive))
    records = request.get('records', False)
    combined = adaptive and mode in ('progress-diagnostic', 'stall-diagnostic', 'restart-diagnostic', 'backlog-diagnostic', 'recovery-diagnostic', 'full')
    if mode == 'full' and adaptive and not records:
        raise ValueError('integrated adaptive matrix requires ordered records')
    if type(records) is not bool or (records and (not probes or native_ws)):
        raise ValueError('coded records require QUIC with contact probes')
    if records and request.get('mode') != 'warm-diagnostic' and not combined:
        raise ValueError('restart with coded records requires the adaptive build')
    native_ws = native_ws or adaptive
    print('records='+json.dumps(records))
    print('native_ws='+json.dumps(native_ws))
    print('contact_probes='+json.dumps(probes))
    print('transport='+transport)
    print('assignments='+json.dumps(assignments(request.get('mode','full'))))
