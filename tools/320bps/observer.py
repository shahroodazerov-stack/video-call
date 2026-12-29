"""CI-only mailbox observer. No packet injection, wall-clock conversion or production logging."""
from contextlib import contextmanager
import hashlib
import json
import os
import re
import socket
import threading
import time


@contextmanager
def gateway(folder, origin):
    path = os.environ['S320_OBSERVER']
    stopped = threading.Event()
    errors = []
    with socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM) as sock, (folder/'mailbox.jsonl').open('x') as log, \
            (folder/'setup.jsonl').open('x') as stages, \
            (folder/'frames.jsonl').open('x') as frames:
        sock.bind(path)
        sock.settimeout(.1)

        def collect():
            try:
                while not stopped.is_set():
                    try:
                        raw = sock.recv(27)
                    except socket.timeout:
                        continue
                    when = (time.monotonic_ns()-origin)//1000000
                    if raw.startswith((b'<', b'>')):
                        print(json.dumps(frame_metadata(raw, when)), file=frames, flush=True)
                        continue
                    if raw in (b'accepted', b'hello', b'direct_tls', b'late_hello', b'extended', b'negotiated', b'failed', b'headers',
                               b'full', b'full_retry', b'resumed', b'x25519', b'p256', b'p384', b'other_group',
                               b'relay_read_end', b'relay_end', b'relay_write_error', b'relay_idle', b'relay_wake',
                               b'quic_records', b'quic_initial', b'quic_negotiated', b'quic_setup_failed', b'h3_stream', b'h3_other',
                               b'health', b'push', b'ws', b'stream', b'other_request', b'delayed_headers'):
                        print(json.dumps(dict(stage=raw.decode('ascii'),gateway_ms=when)),file=stages,flush=True)
                        continue
                    if not re.fullmatch(rb'[0-7][0-9A-HJKMNP-TV-Z]{25}', raw):
                        raise ValueError('invalid gateway observation')
                    print(json.dumps(dict(id=hashlib.sha256(raw).hexdigest(),gateway_ms=when)),file=log,flush=True)
            except Exception as exc:
                errors.append(exc)

        worker = threading.Thread(target=collect, daemon=True)
        worker.start()
        try:
            yield
        finally:
            stopped.set()
            worker.join(2)
            if errors or worker.is_alive():
                raise RuntimeError('mailbox observer failed', errors)


def correlate(folder, observations, histories, count):
    from verify import require
    def rows(name):
        return [json.loads(row) for row in (folder/name).read_bytes().splitlines()]

    require(len(observations)==2*count and len(histories)==2, 'partial observation')
    progress = rows('progress.jsonl')
    phases = {}
    for name in ('stored','submit','commit','shown','confirmed'):
        phases[name] = [row for row in progress if row['event']==name]
        require([e['index'] for e in phases[name]]==list(range(count)), 'partial '+name)
    mailbox = {}
    for event in rows('mailbox.jsonl'):
        mailbox.setdefault(event['id'],event['gateway_ms'])
    reports = {k:[] for k in ('sender','gateway_log','recipient','reopened_log')}
    identities = set()
    for i in range(count):
        uid = phases['stored'][i]['id']
        shown = phases['shown'][i]
        commit = phases['commit'][i]
        tx = phases['submit'][i]
        row,ack = observations[i],observations[count+i]
        digest = row['digest']
        require(uid not in identities and uid==shown['id'] and re.fullmatch('[0-9a-f]{64}',uid), 'peer identity mismatch')
        identities.add(uid)
        require(row['index']==ack['index']==i and row['sender']==tx['sender']==i%2, 'order')
        require(tx['at_ms']==row['send_ms'] and commit['at_ms']==row['observed_commit_ms'] and
                shown['at_ms']==row['shown_ms'] and commit['matching'] and digest==shown['visible'], 'display')
        require(uid in mailbox and tx['at_ms']<=mailbox[uid]<=commit['at_ms'], 'missing or late mailbox observation')
        require(all(items.count(digest)==1 for items in histories), 'reopen count')
        latency = phases['confirmed'][i]['latency_ms']
        require(ack['receipt_ms']==latency and latency>=0, 'receipt timing')
        reports['sender'].append(dict(id=uid,sender='AB'[i%2],send_ms=tx['at_ms'],expected=digest,
                                      receipt_ms=tx['at_ms']+latency,recipient_receipt=True))
        reports['gateway_log'].append(dict(id=uid,gateway_ms=mailbox[uid]))
        reports['recipient'].append(dict(id=uid,recipient='BA'[i%2],commit_ms=commit['at_ms'],
                                         shown_ms=shown['at_ms'],visible=shown['visible'],copies=histories[1-i%2].count(digest)))
        reports['reopened_log'].append(dict(id=uid,reopened=histories[1-i%2][histories[1-i%2].index(digest)]))
    provenance = folder.parent/'provenance.json'
    if provenance.is_file():
        from provenance import identity
        require(json.loads(provenance.read_bytes())['id']==identity(), 'matrix identity')
        run_id = identity()
    else:
        run_id = 'diagnostic-'+os.environ.get('GITHUB_RUN_ID','local')
    for name,items in reports.items():
        (folder.parent/(name+'.json')).write_text(json.dumps(dict(candidate=os.environ.get('GITHUB_SHA'),run_id=run_id,items=items)))


def frame_metadata(raw, when):
    match = re.fullmatch(rb'([<>])([1-9][0-9]{0,9})/([MDAPSHXRE])/([1-9][0-9]{0,9})', raw)
    if not match:
        raise ValueError('invalid gateway frame observation')
    direction, session, kind, size = match.groups()
    kinds = dict(M='message', D='cleanup', A='peer_receipt', P='heartbeat', S='sync',
                 H='presence', X='other', R='relay_receipt', E='empty')
    return dict(direction='in' if direction == b'<' else 'out', session=int(session),
                kind=kinds[kind.decode('ascii')], protobuf_bytes=int(size), gateway_ms=when)
