"""Separate outage and durable backlog diagnostic. No warm-run credit."""
from contextlib import contextmanager
import json
import sys
import time
from pathlib import Path
from paired import APP, PHONES, NS, adb, bottleneck, read, validate, wait_for


@contextmanager
def offline(phone):
    uid = adb(phone,'shell','stat','-c','%u','/data/data/'+APP)
    if not uid.isdecimal() or int(uid)<10000:
        raise RuntimeError('UID unavailable')
    rules = []
    try:
        for tool in ('iptables','ip6tables'):
            for chain, match in [('OUTPUT',['-m','owner','--uid-owner',uid]),('INPUT',['!','-i','lo'])]:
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
    with offline(a):
        start = time.monotonic_ns()
        (folder/'blocked').touch()
        wait_for(a,'queued',start+180*NS)
        expected = wait_for(a,'expected',start+180*NS).split(',')
        if len(set(expected))!=21:
            raise ValueError('invalid sender fixture')
        bulk = read(a,'bulk')
        time.sleep(5)
        adb(a,'shell','am','force-stop',APP)
        (folder/'killed').touch()
        wait_for(a,'restarted',start+280*NS)
        wait_for(b,'watching',start+280*NS)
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
        trace = (folder/'ip.jsonl').open('x')
        # Install queues before lifting the outage rules. Only the private
        # gateway can send app traffic and ADB is outside these IP paths.
        from contextlib import ExitStack
        stack = ExitStack()
        restored,stop = stack.enter_context(bottleneck(a,32001,trace))
    times = {}
    try:
        while len(times)<21:
            rows = read(b,'incoming').split(',')
            elapsed = (time.monotonic_ns()-restored)//1000000
            for i,digest in enumerate(expected):
                if rows.count(digest)>1:
                    raise ValueError('duplicate after restart')
                if digest in rows:
                    times.setdefault(i,elapsed)
            if stop.is_set() or elapsed>1800000 or times.get(20,elapsed)>240000:
                print(json.dumps(dict(status='failed',observations=times)))
                raise TimeoutError('backlog or check-in deadline')
            time.sleep(.25)
    finally:
        stack.close()
        trace.close()
    downloaded = wait_for(b,'downloaded',time.monotonic_ns()+600*NS)
    if not bulk or downloaded!=bulk:
        raise ValueError('attachment mismatch')
    for phone in PHONES:
        adb(phone,'shell','run-as',APP,'touch','files/s320-finish')
    summary = dict(status='diagnostic',offline_ms=outage,urgent_ms=times[20],
                   ordinary_ms=[times[i] for i in range(20)],media_digest_ok=True)
    print(json.dumps(summary))
    (folder/'backlog.json').write_text(json.dumps(summary))


if __name__=='__main__':
    if len(sys.argv)==3 and sys.argv[2]=='history':
        validate()
        expected = read(PHONES[0],'expected').split(',')
        if len(set(expected))!=21:
            raise ValueError('missing expected fixture')
        for phone in PHONES:
            stored = read(phone,'history').split(',')
            if any(stored.count(h)!=1 for h in expected):
                raise ValueError('missing or repeated history')
    else:
        run(Path(sys.argv[1]))
