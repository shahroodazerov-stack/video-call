"""Wall time check with two full-duplex UDP packet sizes on a fresh emulator."""
import io
import json
import os
import socket
import subprocess
import time
from paired import adb, bottleneck, PHONES
from verify import require

phone = PHONES[0]
require(os.environ.get('GITHUB_ACTIONS') == 'true' and
        adb(phone,'shell','getprop','ro.kernel.qemu') == '1' and
        adb(phone,'shell','id','-u') == '0','not a disposable CI emulator')
log = io.StringIO()
exe = '/data/local/tmp/s320-probe'
adb(phone,'push','tools/320bps/probe-android',exe)
adb(phone,'shell','chmod','700',exe)
with socket.socket(socket.AF_INET,socket.SOCK_DGRAM) as host:
    host.bind(('127.0.0.1',32000))
    host.settimeout(60)
    with subprocess.Popen(['adb','-s',phone,'shell','-T',exe],stdin=subprocess.PIPE,
                          stdout=subprocess.PIPE) as proc:
        data,peer = host.recvfrom(1400)
        require(data == b'setup','unexpected calibration packet')
        with bottleneck(phone,32001,log,calibration=True) as (start,stop):
            time.sleep(1)
            proc.stdin.write(b's')
            proc.stdin.flush()
            for n in (372,1172):
                host.sendto(bytes(n),peer)
            for n in (372,1172):
                data,source = host.recvfrom(1400)
                require(len(data)==n and source==peer,'unexpected UDP data')
                print('host received',n+28,'at',time.monotonic_ns()-start)
            require(proc.wait(timeout=60)==0 and proc.stdout.read().strip()==b'OK','device reception')
events = [json.loads(line) for line in log.getvalue().splitlines()]
for q in (320,321):
    rows = [e for e in events if e['token'][0]==q]
    require([e['size'] for e in rows]==[400,1200],'wrong lengths')
    require(rows[0]['arrival']==rows[0]['start'] and rows[1]['start']==rows[0]['end'],'burst credit')
    for e in rows:
        require(e['cause']=='delivered' and e['end']-e['start']==e['size']*25000000,'rate')
        require(2500000000<=e['verdict']-e['end']<2700000000,'propagation')
        print(q,e['size'],e['arrival'],e['start'],e['end'],e['verdict'])
print('UDP route calibration passed')
