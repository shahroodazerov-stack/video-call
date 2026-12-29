"""Dedicated disposable GitHub Actions emulators only. Does not change host networking."""
import base64
import contextlib
from concurrent.futures import ThreadPoolExecutor
import threading
import datetime
import hashlib
import json
import os
from pathlib import Path
import secrets
import selectors
import subprocess
import sys
import time
from observer import gateway, correlate
from boundary import closing_snapshot, snapshot
from provenance import profile as assigned_profile
from link import Link, NS, ROOT, CONTRACT

APP = 'com.aether.messenger.debug'
PHONES = ['emulator-5554', 'emulator-5556']


def adb(phone, *args, **kw):
    return subprocess.check_output(['adb', '-s', phone, *args], timeout=20, **kw).decode().strip()


def validate():
    if os.environ.get('GITHUB_ACTIONS') != 'true' or os.environ.get('S320_DISPOSABLE') != 'yes':
        raise RuntimeError('requires disposable CI emulators')
    for phone in PHONES:
        if adb(phone, 'shell', 'getprop', 'ro.kernel.qemu') != '1' or adb(phone, 'shell', 'id', '-u') != '0':
            raise RuntimeError('wrong endpoint class or unprepared emulator')


def workload(rotation):
    en = ['Mina, wait at gate 4.', 'Ali, do not call now.', 'The 5 pm train is late. Please tell Sara.',
          'Do not take bus 7. Meet me by the library.', 'Please ask Sara to meet me near the old station at 6. Do not bring the blue bag.',
          'I am not at gate 3. Call Mina after 8 pm and tell her the new bus number is 71.']
    fa = ['مینا، ساعت ۵ بیا.', 'علی، الان زنگ نزن.', 'قطار ساعت ۵ دیر می‌رسد. به سارا بگو.',
          'از در ۴ نیا. من کنار کتابخانه هستم.', 'لطفاً به مینا بگو ساعت ۷ کنار ایستگاه قدیمی منتظر من بماند. با خط ۳ نیا.',
          'من در ورودی ۲ نیستم. ساعت ۸ به علی زنگ بزن. شماره اتوبوس جدید 71 است.']
    phrases = ['I’m safe.', 'Please reply.', 'الان نمی‌توانم صحبت کنم.', 'به کمک نیاز دارم.']
    rows = []
    for i in range(6):
        for lang, texts in [('en', en), ('fa', fa)]:
            n = CONTRACT['each_direction'][lang][i]
            prefix = texts[i] + ' #'
            if len(prefix) + 8 > n:
                raise ValueError('insufficient suffix')
            rows.append((lang, prefix, n))
        if i in (0, 2, 3, 5):
            rows.append(('checkin', phrases.pop(0), 0))
    for j in range(16):
        for sender in range(2):
            lang, prefix, n = rows[(j + sender + 4 * rotation) % 16]
            if n:
                yield sender, lang, prefix + secrets.token_hex(n)[:n-len(prefix)]
            else:
                stamp = datetime.datetime.now(datetime.timezone.utc).isoformat(timespec='microseconds')
                yield sender, lang, f'{prefix} ({stamp})'


@contextlib.contextmanager
def bottleneck(phone, seed, output, calibration=False, duration=None, counter_path=None):
    exe = '/data/local/tmp/s320-queue'
    adb(phone, 'push', str(ROOT / 'queue-android'), exe)
    adb(phone, 'shell', 'chmod', '700', exe)
    proc = subprocess.Popen(['adb', '-s', phone, 'shell', '-T', exe],
                            stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True, bufsize=1)
    rules = []
    try:
        if proc.stdout.readline().strip() != 'READY':
            raise RuntimeError('NFQUEUE unavailable, refusing unshaped run')
        # Keep Android's normal filter chains downstream of the measurement hook.
        # A queue verdict resumes at the next hook rather than the next iptables rule.
        def queue(tool, chain, match, number):
            rule = [chain, *match, '-j', 'NFQUEUE', '--queue-num', str(number)]
            adb(phone, 'shell', tool, '-t', 'mangle', '-I', *rule)
            rules.append((tool, rule))

        if calibration:
            queue('iptables', 'OUTPUT', ['-p','udp','--dport','32000'],320)
            queue('iptables', 'INPUT', ['-p','udp','--sport','32000'],321)
        else:
            uid = adb(phone,'shell','stat','-c','%u','/data/data/'+APP)
            if not uid.isdecimal() or int(uid) < 10000:
                raise RuntimeError('invalid application UID')
            # All traffic to or from the private numeric gateway, plus any other socket
            # belonging to this app on output. No public payload destinations in the test.
            for tool in ('iptables','ip6tables'):
                queue(tool,'OUTPUT',['!', '-o','lo','-m','owner','--uid-owner',uid],320)
                if os.environ.get('S320_NUMERIC_DIAGNOSTIC')=='1':
                    # Numeric gateway only. A diagnostic with system resolver replies
                    # disabled must never be admitted as a scored WAN run.
                    for proto in ('tcp','udp'):
                        rule = ['INPUT','-p',proto,'--sport','53','-j','DROP']
                        adb(phone,'shell',tool,'-t','mangle','-I',*rule)
                        rules.append((tool,rule))
                    continue
                for protocol in ('tcp','udp'):
                    queue(tool,'INPUT',['-p',protocol,'--sport','53'],321)
                    queue(tool,'OUTPUT',['-p',protocol,'--dport','53'],320)
            # Include kernel-generated control packets that can lose UID attribution after close.
            queue('iptables','OUTPUT',['-d','10.0.2.2'],320)
            queue('iptables','INPUT',['-s','10.0.2.2'],321)
        start = time.monotonic_ns()
        profile = 'Clean320' if calibration else assigned_profile()
        links = {320: Link(seed, 'up', profile), 321: Link(seed, 'down', profile)}

        classes = {}
        def emit(e, cause, now):
            q, uid = e['token']
            proc.stdin.write(f"{q} {uid} {int(cause=='delivered')}\n")
            proc.stdin.flush()
            print(json.dumps(dict(e, cause=cause, verdict=now,**classes.pop((q,uid)))), file=output, flush=True)

        # A separate thread keeps ADB observation latency out of packet scheduling.
        stop = threading.Event()
        errors = []

        arrivals = 0

        def pump():
            nonlocal arrivals
            import os
            with selectors.SelectSelector() as sel:
                sel.register(proc.stdout, selectors.EVENT_READ)
                buf = b''
                try:
                    while not stop.is_set():
                        # select(2) supports sub-millisecond waits. Epoll rounds them
                        # up, which can miss a delivery just before a blackout.
                        now = time.monotonic_ns() - start
                        wait = min(link.next_wait_ns(now) for link in links.values())
                        if sel.select(wait / NS):
                            chunk = os.read(proc.stdout.fileno(), 4096)
                            if not chunk:
                                raise RuntimeError('queue closed')
                            buf += chunk
                            while b'\n' in buf:
                                line, buf = buf.split(b'\n', 1)
                                q, uid, size, category, flow, kind, span = map(int, line.split())
                                arrivals += 1
                                classes[q,uid] = dict(traffic=('other','dns','gateway_tcp','gateway_udp')[category],
                                                      flow=flow, span=span,
                                                      tcp=('unknown','syn','reset','fin','control','data')[kind])
                                links[q].offer(time.monotonic_ns()-start, size, (q, uid), emit)
                        for link in links.values():
                            link.advance(time.monotonic_ns()-start, emit)
                    end = time.monotonic_ns()-start
                    for link in links.values():
                        link.cancel(end, emit)
                    if duration is not None:
                        print(end, file=duration)
                except Exception as exc:
                    errors.append(exc)
                    stop.set()

        worker = threading.Thread(target=pump, daemon=True)
        worker.start()
        try:
            yield start, stop
        finally:
            # Leave both the rules and the packet pump in place during the ADB reads.
            # No receipt deadline or scoring window is extended by teardown.
            counts = None
            try:
                if counter_path is not None:
                    counts = closing_snapshot(lambda: snapshot(adb, phone, rules), lambda: arrivals)
            finally:
                stop.set()
                worker.join(5)
            if counts is not None and not worker.is_alive():
                with counter_path.open('x') as report:
                    json.dump(counts, report)
            if errors or worker.is_alive():
                raise RuntimeError('packet pump failed', errors)
    finally:
        for tool, rule in reversed(rules):
            try:
                adb(phone, 'shell', tool, '-t', 'mangle', '-D', *rule)
            except subprocess.SubprocessError:
                print('rule cleanup failed, discard emulator', file=sys.stderr)
        with contextlib.suppress(BrokenPipeError):
            proc.stdin.close()
        try:
            proc.wait(5)
        except subprocess.TimeoutExpired:
            proc.terminate()


def read(phone, name):
    return adb(phone, 'shell', f'cat /data/data/{APP}/files/s320-{name} 2>/dev/null || true')


def wait_for(phone, name, until, stopped=None):
    while time.monotonic_ns() < until:
        if stopped and stopped.is_set():
            raise RuntimeError('shaper stopped')
        value = read(phone, name)
        if value:
            return value
        time.sleep(.25)
    raise TimeoutError(name)


@contextlib.contextmanager
def preserve_receipts(pending, checkpoint):
    """Recover app timestamps on abort without extending the run or awarding credit."""
    try:
        yield
    except Exception:
        for index, phone in pending.items():
            try:
                value = read(phone, 'ack'+str(index))
                checkpoint(event='abort_receipt', index=index,
                           latency_ms=int(value) if value else None)
            except (ValueError, OSError, subprocess.SubprocessError) as error:
                print('Receipt snapshot unavailable', index, type(error).__name__, file=sys.stderr)
        raise


@contextlib.contextmanager
def receipt_observers():
    """Read only sender-side markers. Never wake or drive the recipient."""
    closing = threading.Event()
    pool = ThreadPoolExecutor(max_workers=4, thread_name_prefix='receipt')
    try:
        yield pool, closing
    finally:
        closing.set()
        pool.shutdown(wait=True, cancel_futures=True)


def observe_receipt(source, index, start, sent, clicked, cold, stop, closing):
    deadline = 1500000 if cold else sent + 900000
    until = start + deadline * 1000000
    while not closing.is_set() and not stop.is_set() and time.monotonic_ns() <= until:
        value = read(source, 'ack'+str(index))
        observed = time.monotonic_ns()
        if value:
            # Charge the later of host observation and the conservative Android
            # upper bound. An adb call that crosses the deadline cannot qualify.
            if not value.isascii() or not value.isdecimal() or observed > until:
                raise ValueError('invalid or late receipt')
            at = (observed - start + 999999) // 1000000
            device = int(value)
            upper = max(at, clicked + device)
            if upper > deadline or at < clicked or clicked < sent:
                raise ValueError('inconsistent receipt')
            # The click marker may arrive after the actual Android tap. Keep
            # impairment active through the charged timestamp even on the last
            # receipt. Do not change the timestamp or grant more delivery time.
            remaining = start + upper*1000000 - time.monotonic_ns()
            if remaining > 0 and stop.wait(remaining / NS):
                raise RuntimeError('shaper stopped before charged receipt')
            return dict(index=index, receipt_ms=upper-sent, observed_ms=at,
                        clicked_ms=clicked, device_ms=device)
        closing.wait(1)
    raise TimeoutError('ack'+str(index))


def run(out, role, seed, rotation, count):
    validate()
    if not (role in (0,1) and 0 <= rotation < 8 and count in (2,32)):
        raise ValueError('invalid assignment')
    out.mkdir(parents=True, exist_ok=False)
    cold = os.environ.get('S320_COLD') == '1'
    phrases_only = os.getenv('S320_PHRASE_PILOT') == '1'
    speech_review = os.getenv('S320_SPEECH_REVIEW') == '1'
    if speech_review and (cold or count != 2 or phrases_only):
        raise ValueError('speech review is a separate warm diagnostic')
    if phrases_only and (cold or count != 2):
        raise ValueError('check-in pilot is warm diagnostic only')
    if not cold:
        deadline = time.monotonic_ns() + 180*NS
        for phone in PHONES:
            wait_for(phone, 'ready', deadline)
    def checkpoint(**fields):
        with (out/'progress.jsonl').open('a') as log:
            print(json.dumps(fields),file=log)
    pending = {}
    with (out/'duration.ns').open('x') as duration, (out/'ip.jsonl').open('x') as trace, bottleneck(PHONES[role],seed,trace,duration=duration,counter_path=out/'boundary.json') as (start, stop), gateway(out, start), preserve_receipts(pending, checkpoint), receipt_observers() as (pool, closing):
        checkpoint(event='armed',receipt_observer=2,speech_review=speech_review,wifi_only=os.getenv('S320_WIFI_ONLY')=='1',profile=assigned_profile(),portal_probe_diagnostic=os.getenv('S320_PORTAL_DIAGNOSTIC')=='1',gateway_chain=os.getenv('S320_GATEWAY_CHAIN','unknown'),phrase_pilot=phrases_only,numeric_diagnostic=os.getenv('S320_NUMERIC_DIAGNOSTIC')=='1',seed=seed,role=role,rotation=rotation,count=count,cold=cold,
                   candidate=os.environ['GITHUB_SHA'],utc=datetime.datetime.now(datetime.timezone.utc).isoformat())
        if not cold:
            negotiated = [read(phone,'protocol') for phone in PHONES]
            checkpoint(event='warmup',protocol=negotiated,
                       initial=[read(phone,'initial') for phone in PHONES],native=[read(phone,'native') for phone in PHONES],
                       setup_ms=[int(read(phone,'warmup')) for phone in PHONES])
            if os.getenv('S320_EXPECT_RECORDS') == 'true' and negotiated != ['aether-relay-rs/2']*2:
                raise RuntimeError('ordered records diagnostic fell back during warmup')
        def elapsed():
            return (time.monotonic_ns()-start)//1000000
        if cold:
            (out/'armed').touch()
            for phone in PHONES:
                wait_for(phone,'ready',start+1200*NS,stop)
        confirmations = []
        items = workload(rotation)
        if phrases_only:
            items = [(0, 'checkin', 'I’m safe.'), (1, 'checkin', 'به کمک نیاز دارم.')]
        if speech_review:
            items = [(0, 'en', 'Please tell Sara I am safe. Do not call me at five.'),
                     (1, 'fa', 'سلام، من خوب هستم. لطفاً ساعت پنج تماس نگیر.')]
        for i, (sender, lang, text) in enumerate(items):
            if i >= count:
                break
            offset = CONTRACT['offset_s'][(i//2+rotation)%4]*1000
            source, target = PHONES[sender], PHONES[1-sender]
            words = text.rsplit(' (',1)[0] if lang=='checkin' else text
            data = base64.b64encode(words.encode()).decode()
            preparing = elapsed()
            path = f'/data/data/{APP}/files/s320-draft{i}'
            action = 'review' if speech_review else lang
            adb(source, 'shell', f"run-as {APP} sh -c 'echo {action} {data} > {path}.part && mv {path}.part {path}'")
            ready = wait_for(source,'prepared'+str(i),time.monotonic_ns()+90*NS,stop)
            actual_draft = base64.b64decode(ready,validate=True).decode()
            if lang=='checkin':
                if not actual_draft.startswith(words+' (') or not actual_draft.endswith('Z)'):
                    raise ValueError('wrong check-in')
                stamp = actual_draft[len(words)+2:-2]
                datetime.datetime.fromisoformat(stamp)
                text = actual_draft
            if text!=actual_draft:
                raise ValueError('composer changed test input')
            if speech_review:
                if read(source,'corrected'+str(i))!='1':
                    raise ValueError('offline review missing')
                checkpoint(event='corrected',index=i,language=lang)
            checkpoint(event='prepared',index=i,elapsed_ms=elapsed()-preparing)
            if not cold:
                time.sleep(((offset-elapsed())%60000)/1000)
            sent = elapsed()
            checkpoint(event='submit',index=i,sender=sender,language=lang,length=len(text),at_ms=sent)
            pending[i] = source
            adb(source,'shell','run-as',APP,'touch',f'files/s320-send{i}')
            limit = start+1200*NS if cold else start+(sent+600000)*1000000
            for stage in ('clicked','stored'):
                value = wait_for(source,stage+str(i),min(limit,time.monotonic_ns()+60*NS),stop)
                if stage == 'clicked':
                    clicked = elapsed()
                    confirmations.append(pool.submit(observe_receipt, source, i, start, sent, clicked, cold, stop, closing))
                    checkpoint(event=stage,index=i,at_ms=clicked)
                else:
                    checkpoint(event=stage,index=i,at_ms=elapsed(),id=value)
            try:
                actual = wait_for(target, 'commit'+str(i), limit, stop)
                commit = elapsed()
            finally:
                checkpoint(event='sender_status',index=i,at_ms=elapsed(),code=read(source,'status'+str(i)))
                for endpoint,phone in enumerate(PHONES):
                    transitions = read(phone,'connections').splitlines()
                    checkpoint(event='relay',index=i,endpoint=endpoint,transitions=transitions)
                    print('Relay state',endpoint,transitions[-16:],file=sys.stderr,flush=True)
            expected = hashlib.sha256(text.encode()).hexdigest()
            checkpoint(event='commit',index=i,at_ms=commit,matching=actual==expected)
            shown = wait_for(target, 'shown'+str(i), limit, stop)
            if actual != expected or shown != expected:
                raise ValueError('content mismatch')
            shown_at = elapsed()
            checkpoint(event='shown',index=i,at_ms=shown_at,visible=shown,id=read(target,'peerid'+str(i)))
            print(json.dumps(dict(index=i, sender=sender, language=lang, length=len(text),
                                  send_ms=sent, observed_commit_ms=commit, shown_ms=shown_at, digest=expected)), flush=True)
        for i, confirmation in enumerate(confirmations):
            try:
                evidence = confirmation.result()
                latency = evidence['receipt_ms']
            finally:
                for endpoint,phone in enumerate(PHONES):
                    transitions = read(phone,'connections').splitlines()
                    checkpoint(event='receipt_path',index=i,endpoint=endpoint,transitions=transitions)
                    print('Receipt path',endpoint,transitions[-16:],file=sys.stderr,flush=True)
                    changes = read(phone,'depth').splitlines()
                    checkpoint(event='pending',index=i,endpoint=endpoint,changes=changes)
                    print('Outbox depth',endpoint,changes[-20:],file=sys.stderr,flush=True)
            checkpoint(event='confirmed',index=i,latency_ms=latency,observed_ms=evidence['observed_ms'])
            del pending[i]
            print(json.dumps(evidence), flush=True)

    (out/'summary.json').write_text(json.dumps(dict(
        receipt_observer=2, wifi_only=os.getenv('S320_WIFI_ONLY')=='1',profile=assigned_profile(),portal_probe_diagnostic=os.getenv('S320_PORTAL_DIAGNOSTIC')=='1',
        role=role, seed=seed, rotation=rotation, count=count, cold=cold, phrase_pilot=phrases_only, numeric_diagnostic=os.getenv('S320_NUMERIC_DIAGNOSTIC')=='1', duration_ns=int((out/'duration.ns').read_text()),
        candidate=os.environ['GITHUB_SHA'], contract=hashlib.sha256((ROOT/'contract.json').read_bytes()).hexdigest())))
    for phone in PHONES:
        adb(phone, 'shell', 'run-as', APP, 'touch', 'files/s320-finish')


def history(out):
    validate()
    observations = [json.loads(x) for x in (out.parent/'observations.jsonl').read_text().splitlines()]
    summary = json.loads((out/'summary.json').read_bytes())
    hashes = [row['digest'] for row in observations if 'digest' in row]
    if len(set(hashes)) != summary['count']:
        raise ValueError('repeated fixture or incomplete observations')
    histories = []
    for phone in PHONES:
        stored = read(phone, 'history').split(',')
        histories.append(stored)
        if any(stored.count(h) != 1 for h in hashes):
            raise ValueError('reopened history missing or duplicated')
    correlate(out, observations, histories, summary['count'])
    summary['reopened_both'] = True
    (out/'summary.json').write_text(json.dumps(summary))


if __name__ == '__main__':
    if sys.argv[1] == 'history':
        history(Path(sys.argv[2]))
    else:
        run(Path(sys.argv[1]), *map(int, sys.argv[2:]))
