"""Separate software-only media experiment. Never eligible for text scoring."""
import json
import os
from pathlib import Path
import sys
import time

from observer import gateway
from paired import APP, PHONES, NS, adb, bottleneck, read, validate, wait_for
from verify import require, trace


def run(out):
    validate()
    out.mkdir(parents=True, exist_ok=False)
    sender, recipient = PHONES
    limit = time.monotonic_ns() + 240*NS
    digest, size = wait_for(sender,'noteReady',limit).split()
    wait_for(recipient,'noteReady',limit)
    seed = 32001
    cached = os.environ.get('S320_NOTE_CACHE') == '1'
    with (out/'ip.jsonl').open('x') as ip, (out/'duration.ns').open('x') as duration, \
            bottleneck(recipient,seed,ip,duration=duration) as (start, stop), gateway(out,start):
        def checkpoint(name):
            elapsed = (time.monotonic_ns()-start)//1000000
            with (out/'note.jsonl').open('a') as log:
                print(json.dumps(dict(event=name,elapsed_ms=elapsed)), file=log)
            return elapsed

        def marker(name):
            while time.monotonic_ns() < start+1800*NS:
                if (out/'replay-failed').exists():
                    checkpoint('replay_failed')
                    raise RuntimeError('recipient stage failed')
                if stop.is_set():
                    raise RuntimeError('packet pump stopped')
                value = read(recipient,name)
                if value:
                    checkpoint(name)
                    return value
                time.sleep(.25)
            raise TimeoutError(name)

        checkpoint('send')
        adb(sender,'shell','run-as',APP,'touch','files/s320-noteSend')
        wait_for(sender,'noteQueued',start+60*NS,stop)
        checkpoint('queued')
        marker('noteMessage')
        if cached:
            require(marker('noteCached') == digest, 'download digest before restart')
        adb(recipient,'shell','am','force-stop',APP)
        checkpoint('force_stop')
        (out/'replay').touch()
        marker('noteReopened')
        received, samples, play = marker('played').split()
        require(received == digest and int(samples)>0 and int(play)>0,'media mismatch')
        finished = checkpoint('verified')
        adb(sender,'shell','run-as',APP,'touch','files/s320-finish')
    rows = [json.loads(line) for line in (out/'ip.jsonl').read_text().splitlines()]
    costs = trace(rows,seed,int((out/'duration.ns').read_text()))
    result = dict(kind='experimental_note',cached_before_restart=cached,seed=seed,profile='S320',impaired='receiver',
                  elapsed_ms=finished,bytes=int(size),samples=int(samples),playback_ms=int(play),
                  digest_equal=True,layer='emulator',ip=costs)
    (out/'note.json').write_text(json.dumps(result))


if __name__ == '__main__':
    run(Path(sys.argv[1]))
