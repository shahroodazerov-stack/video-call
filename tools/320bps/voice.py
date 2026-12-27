"""Ten-second synthetic operational control. No intelligibility score."""
import json
import subprocess
import time


def ff(*args, data=b''):
    return subprocess.run(['ffmpeg', '-v', 'error', *args, 'pipe:1'], input=data,
                          stdout=subprocess.PIPE, check=True).stdout


raw = ['-ar', '8000', '-ac', '1', '-f', 's16le']
phrase = 'Please call Mina at five. Do not leave before six. The train is late. Please reply.'
pcm = ff('-f', 'lavfi', '-i', 'flite=text=' + phrase, '-af', 'apad', '-t', '10', *raw)
assert len(pcm) == 160000
for mode, expected in [('700C', 1000), ('1300', 1750), ('opus', None)]:
    enc = ['-c:a', 'libcodec2', '-mode', mode, '-f', 'codec2raw']
    dec = ['-f', 'codec2raw', '-mode', mode]
    if mode == 'opus':
        enc = ['-c:a', 'libopus', '-b:a', '6000', '-application', 'voip', '-f', 'ogg']
        dec = ['-f', 'ogg']
    start = time.monotonic_ns()
    encoded = ff(*raw, '-i', 'pipe:0', *enc, data=pcm)
    split = time.monotonic_ns()
    decoded = ff(*dec, '-i', 'pipe:0', '-af', 'aresample=8000,asetpts=N/SR/TB', *raw, data=encoded)
    end = time.monotonic_ns()
    if expected is not None and len(encoded) != expected:
        raise ValueError('unexpected frame size')
    if len(decoded) != len(pcm) or not any(decoded):
        raise ValueError('bad playback length or silence')
    print(json.dumps(dict(mode=mode, bytes=len(encoded), samples=len(decoded)//2,
                          encode_ms=(split-start)/1e6, decode_ms=(end-split)/1e6,
                          ideal_seconds=len(encoded)/40,
                          checkpoints={n:(len(encoded)+n-1)//n for n in (256,512,1024,4096,65536)})))
