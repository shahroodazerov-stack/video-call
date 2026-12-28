import random
import unittest
from link import Link, NS
from verify import audit, DIGEST, C


class Scheduler(unittest.TestCase):
    def setUp(self):
        self.link = Link(1, 'up')
        self.events = []

    def emit(self, e, cause, now):
        self.events.append((e, cause, now))

    def test_submillisecond_deadline_before_blackout(self):
        self.link.rng = random.Random(0)
        due = 45*NS - 622_000
        end = due - 2500_000_000
        self.link.offer(end - NS, 40, (320, 1), self.emit)
        self.assertEqual(self.link.next_wait_ns(end-81), 81)
        self.link.advance(end, self.emit)
        self.assertEqual(self.link.next_wait_ns(due-300_000), 300_000)
        self.link.advance(due-1, self.emit)
        self.assertFalse(self.events)
        self.assertEqual(self.link.next_wait_ns(due+1), 0)
        self.link.advance(due, self.emit)
        self.assertEqual(self.events[0][1:], ('delivered', due))
        self.assertEqual(self.link.next_wait_ns(due), 5_000_000)

    def test_short_contacts_do_not_score_as_s320(self):
        from verify import companion_trace, trace
        for profile in ('Short','Clean320'):
            rows = []
            def record(event, cause, when):
                rows.append(dict(event,cause=cause,verdict=when))
            for q,direction in ((320,'up'),(321,'down')):
                link = Link(32001,direction,profile)
                link.offer(0, 500, (q,1), record)
                link.advance(15*NS, record)
                link.offer(20*NS, 100, (q,2), record)
                link.advance(25*NS, record)
                link.offer(315*NS, 100, (q,3), record)
                link.advance(320*NS, record)
            result = companion_trace(rows,32001,320*NS,profile)
            self.assertEqual(result['up']['service_ns'], (15 if profile=='Short' else 17.5)*NS)
            if profile=='Short':
                self.assertEqual(result['up']['bytes']['blackout'], 600)
                with self.assertRaises(ValueError):
                    trace(rows,32001,320*NS)

    def test_rate_diagnostics_are_separate(self):
        import os
        from unittest.mock import patch
        from assignments import assignments
        from provenance import profile
        from verify import companion_trace, trace
        modes = assignments('rate-diagnostic')
        self.assertEqual(len(modes), 4)
        for assignment, name, millis in zip(modes, ('Original2G','Severe','Extreme','Experimental'),
                                             (100,400,1600,100000), strict=True):
            with patch.dict(os.environ, S320_KIND=assignment['kind']):
                self.assertEqual(profile(), name)
            events = []
            def record(event, cause, when):
                events.append(dict(event,cause=cause,verdict=when))
            for q, direction in [(320,'up'),(321,'down')]:
                link = Link(32001,direction,name)
                link.offer(0,400,(q,1),record)
                link.advance(link.queue[0]['due'],record)
            result = companion_trace(events,32001,110*NS,name)
            for direction in ('up','down'):
                self.assertEqual(result[direction]['service_ns'], millis*1000000)
            with self.assertRaises(ValueError):
                trace(events,32001,110*NS)
            events[0]['due'] -= 1
            with self.assertRaises(ValueError):
                companion_trace(events,32001,110*NS,name)

    def test_blackout(self):
        for t in (32, 42, 43, 50):
            self.link.offer(t * NS, 420, t, self.emit)
        self.link.advance(60 * NS, self.emit)
        self.assertEqual(self.link.totals['service_ns'], 13 * NS)
        self.assertEqual(self.link.used, 0)
        self.assertEqual(len(self.events), 4)
        self.assertFalse(any(c == 'delivered' for _, c, _ in self.events))
        self.link.offer(60 * NS, 400, 1, self.emit)
        self.assertEqual(self.link.queue[0]['end'], 70 * NS)

    def test_capacity(self):
        self.link.offer(0, 4096, 1, self.emit)
        self.link.offer(NS, 20, 2, self.emit)
        self.assertEqual(self.link.totals['overflow'], 20)
        self.link.cancel(NS, self.emit)
        self.assertEqual(self.link.totals['cancelled'], 4096)

    def test_aggregate(self):
        for d in ('up', 'down'):
            link = Link(42, d, 'Clean320')
            for size in (400, 1200):
                link.offer(7 * NS, size, d, self.emit)
            self.assertEqual([e['end'] for e in link.queue], [17 * NS, 47 * NS])
            link.advance(49_499_999_999, self.emit)
            self.assertEqual(link.totals['delivered'], 400)
            link.advance(49_500_000_000, self.emit)
            self.assertEqual(link.totals['delivered'], 1600)

    def test_seed(self):
        for d in ('up', 'down'):
            link = Link(32001, d)
            oracle = random.Random('32001/' + d)
            for i in range(10000):
                t = i * 60 * NS
                link.offer(t, 40, i, self.emit)
                link.advance(t + 4 * NS, self.emit)
                self.assertEqual(self.events[-1][1] == 'random', oracle.random() < .25)
            self.assertTrue(.23 < link.totals['random'] / 400000 < .27)


def fixture():
    runs = []
    for i in range(8):
        items = []
        for j in range(32):
            lang = ('en', 'fa', 'checkin')[min(2, j // 12)]
            send = (j * 60 + C['offset_s'][(j // 2 + i) % 4]) * 1000
            items.append(dict(id=str(i * 32 + j), sender='AB'[j % 2], recipient='BA'[j % 2],
                              expected='a'*64, visible='a'*64, reopened='a'*64, copies=1,
                              recipient_receipt=True, send_ms=send, commit_ms=send+1,
                              shown_ms=send+2, receipt_ms=send+3,
                              codepoints=(32, 64, 100)[j // 4 % 3], **{'class': lang}))
        runs.append(dict(items=items, seed=32001+i%4, role='AB'[i//4], draw_ms=10, complete=True,
                         candidate='b'*40, profile='S320', endpoints=['emulator']*2,
                         gates=dict.fromkeys(C['gates'], True), end_ms=2000000,
                         up_serialized_bits=32, down_serialized_bits=32))
    return dict(candidate='b'*40, base=C['base'], contract=DIGEST, freeze_ms=1, runs=runs)


class Evidence(unittest.TestCase):
    def test_denominator(self):
        self.assertEqual(len(audit(fixture(), 'b'*40)), 8)

    def test_invalid(self):
        for mutate in (lambda r: r.update(up_serialized_bits=640001),
                       lambda r: r['items'][0].update(receipt_ms=None),
                       lambda r: r['items'][1].update(id='0'),
                       lambda r: r.update(endpoints=['physical']*2),
                       lambda r: r.update(seed=17),
                       lambda r: r['items'].pop(),
                       lambda r: r['gates'].update(calibration=False)):
            data = fixture()
            mutate(data['runs'][0])
            with self.assertRaises(ValueError):
                audit(data, 'b'*40)


class Independent(unittest.TestCase):
    def test_ip_replay(self):
        from verify import trace
        events = []
        for q, direction in [(320,'up'), (321,'down')]:
            link = Link(32001, direction)

            def collect(e, cause, when):
                events.append(dict(e,cause=cause,verdict=when))

            for i in range(10):
                start = i*60*NS
                link.offer(start,400,(q,i),collect)
                link.advance(start+12500000000,collect)
        stats = trace(events,32001,600*NS)
        self.assertEqual(stats['up']['service_ns'],100*NS)
        packet = next(e for e in events if e['cause']=='delivered')
        packet['verdict'] -= 1
        with self.assertRaisesRegex(ValueError,'early packet'):
            trace(events,32001,600*NS)

    def test_workload(self):
        from paired import workload
        for rotation in range(8):
            rows = list(workload(rotation))
            self.assertEqual(len(rows),32)
            for sender in (0,1):
                for lang in ('en','fa'):
                    sizes = [len(t) for d,l,t in rows if l == lang and d == sender]
                    self.assertEqual(sorted(sizes),[32,32,64,64,100,100])
                self.assertEqual(len(set(t for d,l,t in rows if l=='checkin' and d==sender)),4)

    def test_score_keeps_synthetic_trace_diagnostic(self):
        from paired import workload
        from score import score
        from pathlib import Path
        import tempfile
        import json
        import hashlib
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root/'s320').mkdir()
            rows = []
            for i,(sender,lang,text) in enumerate(workload(0)):
                t = (i*60+C['offset_s'][i//2%4])*1000
                rows.append(dict(index=i,sender=sender,language=lang,length=len(text),
                                 digest=hashlib.sha256(text.encode()).hexdigest(),
                                 send_ms=t,observed_commit_ms=t+100,shown_ms=t+101))
            rows.extend(dict(index=i,receipt_ms=103,clicked_ms=rows[i]['send_ms']+1,
                             observed_ms=rows[i]['send_ms']+103,device_ms=101) for i in range(32))
            def save(path, data):
                path.write_text(''.join(json.dumps(row)+'\n' for row in data))
            save(root/'observations.jsonl', rows)
            meta = dict(seed=32001,role=0,count=32,rotation=0,contract=DIGEST,
                        candidate='a'*40,reopened_both=True,receipt_observer=2,duration_ns=1920*NS)
            (root/'s320/summary.json').write_text(json.dumps(meta))
            events = []
            for q,direction in [(320,'up'),(321,'down')]:
                link = Link(32001,direction)
                def emit(e,cause,now):
                    events.append(dict(e,cause=cause,verdict=now))
                for i in range(32):
                    link.offer(i*60*NS,400,(q,i),emit)
                    link.advance(i*60*NS+12500000000,emit)
            save(root/'s320/ip.jsonl',events)
            counters = [dict(tool=tool,chain=chain,queue=q,rules=n,packets=packets,ip_bytes=400*packets)
                        for tool,packets,extra in [('iptables',32,1),('ip6tables',0,0)]
                        for chain,q,n in [('INPUT',321,2+extra),('OUTPUT',320,3+extra)]]
            path = root/'s320/boundary.json'
            for change in (dict(ip_bytes=1),dict(packets=31),dict(rules=4),dict(tool='ip6tables')):
                path.write_text(json.dumps([dict(counters[0],**change),*counters[1:]]))
                with self.assertRaises(ValueError):
                    score(root,'a'*40)
            path.write_text(json.dumps(counters))
            result = score(root,'a'*40)
            self.assertEqual(result['by_group']['text']['n'],24)
            self.assertEqual(result['status'],'diagnostic')
            rows[32]['observed_ms'] += 900001
            save(root/'observations.jsonl',rows)
            with self.assertRaisesRegex(ValueError,'late receipt'):
                score(root,'a'*40)
            save(root/'observations.jsonl',rows[:-1])
            with self.assertRaisesRegex(ValueError,'missing observations'):
                score(root,'a'*40)


class Incomplete(unittest.TestCase):
    def test_timeout(self):
        import tempfile
        from pathlib import Path
        from attempt import record
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            report = record(root,32,'failure')
            self.assertEqual(report['status'],'failed')
            self.assertEqual(len(report['missing']),32)
            self.assertIsNone(report['missing'][0]['latency_ms'])
            self.assertEqual(report['incomplete_latency'],'infinite')

    def test_only_attested_warm_profiles_are_eligible(self):
        from bundle import require_warm
        meta = dict(profile="S320",cold=False, numeric_diagnostic=False, phrase_pilot=False, portal_probe_diagnostic=False,
                    candidate='a'*40, count=32, role=1, rotation=4, seed=32001)
        armed = dict(meta,event='armed')
        require_warm(meta, armed, 4)
        with self.assertRaises(ValueError):
            require_warm(dict(meta,profile='Short'), dict(armed,profile='Short'), 4)
        for key in ('cold','numeric_diagnostic','phrase_pilot','portal_probe_diagnostic'):
            with self.assertRaises(ValueError):
                require_warm(dict(meta, **{key:True}), armed, 4)
            with self.assertRaises(ValueError):
                require_warm(meta, {k:v for k,v in armed.items() if k!=key}, 4)
        with self.assertRaises(ValueError):
            require_warm(meta, dict(armed,seed=32003), 4)

    def test_bundle_does_not_publish_partial_input(self):
        from bundle import assemble
        import tempfile
        from pathlib import Path
        import json
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            dest = root/'new'
            (root/'freeze.json').write_text(json.dumps(dict(candidate='a'*40,base=C['base'],contract=DIGEST)))
            with self.assertRaises(FileNotFoundError):
                assemble(root,dest,'a'*40)
            self.assertFalse((dest/'manifest.json').exists())

    def test_aborted_receipts_are_diagnostic_only(self):
        from unittest.mock import patch
        from paired import preserve_receipts
        rows = []
        with patch('paired.read', side_effect=['54321', '', 'bad']):
            with self.assertRaisesRegex(TimeoutError, 'commit2'):
                with preserve_receipts({0:'a', 1:'b', 2:'a'}, lambda **row: rows.append(row)):
                    raise TimeoutError('commit2')
        self.assertEqual(rows, [dict(event='abort_receipt', index=0, latency_ms=54321),
                                dict(event='abort_receipt', index=1, latency_ms=None)])

    def test_mailbox_observer_and_correlation(self):
        from observer import gateway, correlate
        from unittest.mock import patch
        from pathlib import Path
        import hashlib, json, os, socket, tempfile, time
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            folder = root/'s320'
            folder.mkdir()
            endpoint = str(root/'mailbox.sock')
            raw = b'01ARZ3NDEKTSV4RRFFQ69G5FAV'
            uid = hashlib.sha256(raw).hexdigest()
            with patch.dict(os.environ, S320_OBSERVER=endpoint), gateway(folder,time.monotonic_ns()):
                with socket.socket(socket.AF_UNIX,socket.SOCK_DGRAM) as sock:
                    sock.sendto(b'hello',endpoint)
                    sock.sendto(raw,endpoint)
                for _ in range(100):
                    if (folder/'mailbox.jsonl').stat().st_size:
                        break
                    time.sleep(.01)
            stage = json.loads((folder/'setup.jsonl').read_text())
            self.assertEqual(set(stage), {'stage','gateway_ms'})
            self.assertEqual(stage['stage'], 'hello')
            self.assertNotIn(raw,(folder/'mailbox.jsonl').read_bytes())
            events = [dict(event='submit',sender=0,at_ms=0),dict(event='stored',id=uid),
                      dict(event='commit',matching=True,at_ms=2000),dict(event='shown',at_ms=2001,id=uid,visible='d'),
                      dict(event='confirmed',latency_ms=3000)]
            (folder/'progress.jsonl').write_text('\n'.join(json.dumps(dict(index=0,**e)) for e in events))
            rows = [dict(index=0,digest='d',sender=0,send_ms=0,observed_commit_ms=2000,shown_ms=2001),
                    dict(index=0,receipt_ms=3000)]
            correlate(folder,rows,[['d'],['d']],1)
            self.assertEqual(json.loads((root/'gateway_log.json').read_bytes())['items'][0]['id'],uid)
            with self.assertRaisesRegex(ValueError,'reopen'):
                correlate(folder,rows,[['d'],['d','d']],1)
            (folder/'mailbox.jsonl').write_text('')
            with self.assertRaisesRegex(ValueError,'mailbox'):
                correlate(folder,rows,[['d'],['d']],1)

    def test_partial_matrix_preserves_assigned_denominators(self):
        from attempt import latency_groups
        events = [dict(index=0,event='submit',sender=0,language='en',at_ms=3000),
                  dict(index=0,event='commit',matching=True,at_ms=4900),
                  dict(index=0,event='shown',at_ms=5100)]
        result = latency_groups(events,0)
        self.assertEqual(result['all']['outcomes'], {'shown':1,'unsubmitted':31})
        self.assertEqual(result['text']['expected'],24)
        self.assertEqual(result['B/checkin']['expected'],4)
        self.assertEqual(result['A/en']['median_ms'],'infinite')
        self.assertEqual(result['checkin']['p95_ms'],'infinite')
        events[1]['matching'] = False
        self.assertEqual(latency_groups(events,0)['all']['outcomes']['mismatch'],1)

    def test_late_urgent_preserves_ordinary_progress(self):
        import backlog, json, tempfile
        from pathlib import Path
        from contextlib import contextmanager, nullcontext
        from unittest.mock import patch
        from threading import Event
        now = 0
        def advance(seconds):
            nonlocal now
            now += int(seconds * NS)
        expected = ','.join(str(i) for i in range(21))
        def marker(phone, name):
            return {'bulk':'digest','pending':str(now),'incoming':expected if now>=550*NS else ''}.get(name,'')
        @contextmanager
        def shape(phone, seed, trace, duration, counter_path):
            counter_path.write_text('[]')
            start = now
            yield start,Event()
            print(now-start,file=duration)
        with tempfile.TemporaryDirectory() as tmp, patch.multiple(backlog, validate=lambda:None,
                offline=lambda phone:nullcontext(), gateway=lambda *args:nullcontext(), read=marker, adb=lambda *args:None, bottleneck=shape,
                wait_for=lambda phone,key,*args:expected if key=='expected' else 'digest',
                audit_trace=lambda *args:{},verify_app=lambda counters,packets:self.assertEqual(counters,[])), patch('backlog.time') as clock:
            clock.monotonic_ns.side_effect = lambda:now
            clock.sleep.side_effect = advance
            folder = Path(tmp)/'s320'
            with patch('sys.stdout'), self.assertRaisesRegex(TimeoutError,'check-in'):
                backlog.run(folder)
            report = json.loads((folder/'backlog.json').read_text())
            self.assertEqual(report['status'],'failed')
            self.assertGreater(report['urgent_ms'],240000)
            self.assertEqual(len([i for i in report['ordinary_ms'] if i is not None]),20)
            self.assertTrue(report['media_digest_ok'])
            rows = [json.loads(line) for line in (folder/'backlog.jsonl').read_text().splitlines()]
            self.assertEqual(next(x['matched'] for x in rows if x['event']=='after_recovery'), 21)
            self.assertEqual(sum(x['event']=='drainState' for x in rows), 2)

    def test_backlog_diagnostic_does_not_replace_full_matrix(self):
        from assignments import assignments
        full = assignments('full')
        self.assertEqual([x['rotation'] for x in full if 'kind' not in x], list(range(8)))
        self.assertEqual([x['role'] for x in full if x.get('kind')=='cold'], [0,1])
        self.assertEqual(assignments('warm-diagnostic'),[full[0],full[4]])
        self.assertEqual(assignments('restart-diagnostic'),full[-3:])
        self.assertEqual(assignments('backlog-diagnostic'), [full[-1]])
        self.assertEqual(assignments('recovery-diagnostic'), [full[0],full[4],*full[-3:]])
        self.assertEqual(len(assignments('contact-diagnostic')), 4)
        self.assertEqual(full[-1]['kind'],'backlog')
        with self.assertRaises(ValueError):
            assignments('partial')

    def test_offline_rules_release_on_abort(self):
        import backlog
        from unittest.mock import patch
        with patch('backlog.adb',return_value='10011') as command:
            with self.assertRaises(TimeoutError):
                with backlog.offline('a'):
                    raise TimeoutError()
        calls = [call.args for call in command.call_args_list][1:]
        installed = [cmd for cmd in calls if cmd[3]=='-I']
        self.assertEqual(len(installed),4)
        self.assertEqual([cmd[5:7] for cmd in installed if cmd[4]=='INPUT'],[('-s','10.0.2.2')])
        self.assertEqual([cmd[4:] for cmd in calls if cmd[3]=='-D'],[cmd[4:] for cmd in reversed(installed)])
