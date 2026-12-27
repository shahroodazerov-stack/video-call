"""Preflight only on a disposable dedicated emulator. No production data."""
import io
import json
import os
import subprocess
import time
from paired import adb, bottleneck, PHONES
from verify import require

phone = PHONES[0]
require(os.environ.get('GITHUB_ACTIONS') == 'true' and
        adb(phone,'shell','getprop','ro.kernel.qemu') == '1' and
        adb(phone,'shell','id','-u') == '0','not a disposable CI emulator')
log = io.StringIO()
with bottleneck(phone,32001,log) as (start,stop):
    # A 372-byte ping payload plus 20 IPv4 and 8 ICMP bytes.
    command = ['adb','-s',phone,'shell','ping','-c','1','-W','42','-s','372','10.0.2.2']
    result = subprocess.run(command,timeout=50,capture_output=True)
    print('echo exit',result.returncode)
    while not stop.is_set() and time.monotonic_ns()-start < 61000000000:
        time.sleep(.1)
events = [json.loads(line) for line in log.getvalue().splitlines()]
for q in (320,321):
    rows = [e for e in events if e['token'][0]==q]
    print('direction', q, 'packets',len(rows),'bytes',sum(e['size'] for e in rows))
    require(rows, 'empty direction')
    for e in rows:
        if e['cause']=='delivered':
            require(e['due'] <= e['verdict'] < e['cutoff'], 'verdict timing')
probes = [e for e in events if e['size']==400 and e['token'][0]==320 and 'end' in e]
require(probes and probes[0]['end']-probes[0]['start']==10000000000,'probe serialization')
print('route probe observed, not a scored workload')
