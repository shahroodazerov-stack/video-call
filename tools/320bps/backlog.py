"""Separate outage and durable backlog diagnostic. No warm-run credit."""
from contextlib import contextmanager, ExitStack
import json
import sys
import time
from pathlib import Path
from verify import LIMIT, trace as audit_trace
from observer import gateway
from boundary import verify_app
from paired import APP, PHONES, NS, adb, bottleneck, read, validate, wait_for


@contextmanager
def offline(phone):
    uid = adb(phone,'shell','stat','-c','%u','/data/data/'+APP)
    if not uid.isdecimal() or int(uid)<10000:
        raise RuntimeError('UID unavailable')
    rules = []
    try:
        # The disposable fixture has a single numeric private gateway. Stop every app
        # socket plus both directions for that gateway (including ownerless TCP).
        # Other processes must retain Android network validation during the outage.
        for tool,chain,match in [
            ('iptables','OUTPUT',['-m','owner','--uid-owner',uid]),
            ('ip6tables','OUTPUT',['-m','owner','--uid-owner',uid]),
            ('iptables','OUTPUT',['-d','10.0.2.2']),
            ('iptables','INPUT',['-s','10.0.2.2']),
        ]:
            rule = [chain,*match,'-j','DROP']
            adb(phone,'shell',tool,'-I',*rule)
            rules.append((tool,rule))
        yield
    finally:
        for tool,rule in reversed(rules):
            adb(phone,'shell',tool,'-D',*rule)


def run(folder):
    validate()
    folder.mkdir(parents=True,exist_ok=False)
    a,b = PHONES
    def log(event, **fields):
        with (folder/'backlog.jsonl').open('a') as progress:
            print(json.dumps(dict(event=event, elapsed_ms=(time.monotonic_ns()-start)//1000000,
                                  **fields)),file=progress)
    times = {}
    with ExitStack() as stack:
        with offline(a):
            start = time.monotonic_ns()
            log('blocked')
            (folder/'blocked').touch()
            wait_for(a,'queued',start+180*NS)
            expected = wait_for(a,'expected',start+180*NS).split(',')
            if len(set(expected))!=21:
                raise ValueError('invalid sender fixture')
            bulk = read(a,'bulk')
            log('queued', unique=len(set(expected)), bulk=bool(bulk))
            time.sleep(5)
            adb(a,'shell','am','force-stop',APP)
            log('stopped')
            (folder/'killed').touch()
            wait_for(a,'restarted',start+280*NS)
            wait_for(b,'watching',start+280*NS)
            log('restarted')
            while time.monotonic_ns()<start+300*NS:
                if read(b,'incoming'):
                    raise ValueError('delivery during outage')
                time.sleep(.5)
            last = read(a,'pending')
            time.sleep(2)
            if not last or read(a,'pending')==last:
                raise ValueError('pending observations stopped during outage')
            adb(a,'shell','run-as',APP,'touch','files/s320-restoring')
            outage = (time.monotonic_ns()-start)//1000000
            log('restoring',offline_ms=outage)
            trace = stack.enter_context((folder/'ip.jsonl').open('x'))
            duration = stack.enter_context((folder/'duration.ns').open('x'))
            # Install queues before lifting the outage. Measure from shaper activation.
            restored,stop = stack.enter_context(bottleneck(a,32001,trace,duration=duration,
                                                            counter_path=folder/'boundary.json'))
            stack.enter_context(gateway(folder,restored))
        urgent_late = False
        while len(times)<21:
            rows = read(b,'incoming').split(',')
            elapsed = (time.monotonic_ns()-restored)//1000000
            for i,digest in enumerate(expected):
                if rows.count(digest)>1:
                    log('duplicate',index=i)
                    raise ValueError('duplicate after restart')
                if digest in rows and i not in times:
                    times[i] = elapsed
                    log('observed',index=i,latency_ms=elapsed)
            if stop.is_set():
                raise RuntimeError('backlog shaper stopped')
            if not urgent_late and times.get(20,elapsed)>LIMIT['urgent']:
                urgent_late = True
                log('urgent_timeout')
            # A missed urgent deadline must not erase later ordinary observations.
            if elapsed>LIMIT['backlog20']:
                log('deadline',missing=sorted(set(range(21))-times.keys()))
                break
            time.sleep(.25)
    packets = [json.loads(row) for row in (folder/'ip.jsonl').read_bytes().splitlines()]
    audit = audit_trace(packets,32001,int((folder/'duration.ns').read_text()))
    verify_app(json.loads((folder/'boundary.json').read_bytes()), packets)
    log('healthy_restored')
    try:
        downloaded = wait_for(b,'downloaded',time.monotonic_ns()+600*NS)
    finally:
        # Only numeric counts and state names. The original S320 timings remain frozen.
        rows = read(b,'incoming').split(',')
        log('after_recovery',matched=sum(h in rows for h in expected),
            photo=read(b,'photoArrived')=='1',digest_seen=bool(read(b,'downloaded')))
        for index,phone in enumerate(PHONES):
            fields = ('drainState','drainDepth') + (('drainMedia',) if index==0 else ())
            for name in fields:
                values = read(phone,name).splitlines()
                if any(len(v.split())!=2 or not v.split()[0].isdecimal() or not v.split()[1].isalnum() for v in values):
                    raise ValueError('invalid recovery marker')
                log(name,endpoint=index,transitions=values)
    if not bulk or downloaded!=bulk:
        raise ValueError('attachment mismatch')
    for phone in PHONES:
        adb(phone,'shell','run-as',APP,'touch','files/s320-finish')
    failed = urgent_late or len(times)!=21 or any(times.get(i,0)>LIMIT['backlog20'] for i in range(20))
    summary = dict(status='failed' if failed else 'diagnostic',offline_ms=outage,urgent_ms=times.get(20),
                   ordinary_ms=[times.get(i) for i in range(20)],media_digest_ok=True,ip=audit)
    print(json.dumps(summary))
    (folder/'backlog.json').write_text(json.dumps(summary))
    if failed:
        raise TimeoutError('backlog or check-in deadline')


def verify_deadlines(summary, events):
    """Check the independent progress file before crediting an impaired drain."""
    prefix = ['blocked','queued','stopped','restarted','restoring']
    if [row['event'] for row in events[:5]] != prefix or any(
            a['elapsed_ms'] > b['elapsed_ms'] for a,b in zip(events,events[1:])):
        raise ValueError('restart sequence')
    if events[1]['unique'] != 21 or events[1]['bulk'] is not True:
        raise ValueError('incomplete offline queue')
    if events[4]['offline_ms'] != summary['offline_ms'] or summary['offline_ms'] < LIMIT['outage']:
        raise ValueError('short outage')
    times = {}
    restored = False
    for event in events[5:]:
        kind = event['event']
        if kind == 'healthy_restored' and not restored:
            restored = True
        elif kind == 'observed':
            i = event['index']
            ms = event['latency_ms']
            if restored or type(i) is not int or i not in range(21) or i in times:
                raise ValueError('invalid or repeated observation')
            if type(ms) is not int or not 0 < ms <= LIMIT['urgent' if i == 20 else 'backlog20']:
                raise ValueError('missed deadline')
            times[i] = ms
        elif not restored or kind in ('duplicate','deadline','urgent_timeout','healthy_restored'):
            raise ValueError('invalid drain event')
    if not restored or len(times)!=21 or [times[i] for i in range(21)]!=summary['ordinary_ms']+[summary['urgent_ms']]:
        raise ValueError('unobserved delivery')
    if summary['media_digest_ok'] is not True or summary['reopened_both'] is not True:
        raise ValueError('missing media or histories')


def check_histories(expected, histories):
    if len(expected)!=21 or len(set(expected))!=21 or len(histories)!=2:
        raise ValueError('missing expected fixture or endpoint')
    ordinary = expected[:20]
    orders = []
    for stored in histories:
        if any(stored.count(h)!=1 for h in expected):
            raise ValueError('missing or repeated history')
        orders.append([h for h in stored if h in ordinary])
    if orders[0]!=orders[1] or orders[0] not in (ordinary, ordinary[::-1]):
        raise ValueError('ordinary message order differs after reopening')


if __name__=='__main__':
    if len(sys.argv)==3 and sys.argv[2]=='history':
        validate()
        path = Path(sys.argv[1])/'backlog.json'
        result = json.loads(path.read_bytes())
        result['reopened_both'] = False
        try:
            check_histories(read(PHONES[0],'expected').split(','),
                            [read(phone,'history').split(',') for phone in PHONES])
            result['reopened_both'] = True
            if result['status'] == 'diagnostic':
                events = [json.loads(line) for line in path.with_suffix('.jsonl').read_bytes().splitlines()]
                verify_deadlines(result, events)
        except Exception:
            result['status'] = 'failed'
            raise
        finally:
            if not result['reopened_both']:
                result['status'] = 'failed'
            path.write_text(json.dumps(result))
    else:
        run(Path(sys.argv[1]))
