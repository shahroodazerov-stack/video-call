"""Wall time check with two full-duplex UDP packet sizes on a fresh emulator."""
import io
import json
import os
import subprocess
import time
from paired import adb, bottleneck, PHONES
from verify import require
from boundary import reconcile, snapshot

phone = PHONES[0]
require(os.environ.get('GITHUB_ACTIONS') == 'true' and
        adb(phone,'shell','getprop','ro.kernel.qemu') == '1' and
        adb(phone,'shell','id','-u') == '0','not a disposable CI emulator')
log = io.StringIO()
exe = '/data/local/tmp/s320-probe'
adb(phone,'push','tools/320bps/probe-android',exe)
adb(phone,'shell','chmod','700',exe)
with bottleneck(phone,32001,log,calibration=True) as (start,stop):
    time.sleep(1)
    result = subprocess.run(['adb','-s',phone,'shell','-T',exe],timeout=110)
    print('UDP loopback exit',result.returncode,'elapsed_ns',time.monotonic_ns()-start)
    rules = [('iptables', [chain,'-j','NFQUEUE','--queue-num',q])
             for chain,q in [('INPUT','321'),('OUTPUT','320')]]
    counters = snapshot(adb, phone, rules)
    print('Kernel counters', counters)
events = [json.loads(line) for line in log.getvalue().splitlines()]
reconcile(counters,events)
for q in (320,321):
    rows = [e for e in events if e['token'][0]==q]
    require([e['size'] for e in rows]==[400,1200],'wrong lengths')
    require(rows[0]['arrival']==rows[0]['start'] and rows[1]['start']==rows[0]['end'],'burst credit')
    for e in rows:
        require(e['cause']=='delivered' and e['end']-e['start']==e['size']*25000000,'rate')
        require(2500000000<=e['verdict']-e['end']<2700000000,'propagation')
        print(q,e['size'],e['arrival'],e['start'],e['end'],e['verdict'])
require(result.returncode == 0, 'kernel delivery failed')
print('UDP loopback calibration passed')
