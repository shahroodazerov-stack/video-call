"""Synthetic application fixtures only, never part of the packaged app."""
import hashlib
import io
from pathlib import Path
import subprocess
import urllib.request
import zipfile

folder = Path('fixture')
folder.mkdir()
catalog = Path('core/media/src/main/kotlin/com/aether/core/media/transcription/TranscriptionModels.kt').read_text()
for lang, name, voice, phrase in [
    ('en','vosk-model-small-en-us-0.15','en-us','please tell sara i am safe do not call me at five'),
    ('fa','vosk-model-small-fa-0.42','fa','سلام من خوب هستم لطفا ساعت پنج تماس نگیر')]:
    url = 'https://alphacephei.com/vosk/models/'+name+'.zip'
    with urllib.request.urlopen(url,timeout=120) as response:
        if response.geturl()!=url:
            raise ValueError('unexpected redirect')
        data=response.read(80000001)
    digest=hashlib.sha256(data).hexdigest()
    row, = [line for line in catalog.splitlines() if '"'+name+'"' in line]
    if digest not in row or str(len(data)) not in row.replace('_',''):
        raise ValueError('model pin mismatch')
    dest=folder/'media/models'/name
    with zipfile.ZipFile(io.BytesIO(data)) as archive:
        archive.extractall(dest)
    (dest/'.sha256').write_text(digest)
    (folder/(lang+'.txt')).write_text(phrase)
    for variant, suffix in [('quiet',''),('noise','+f3')]:
        subprocess.run(['espeak-ng','-v',voice+suffix,'-s','130','-w','sample.wav',phrase],check=True)
        if variant=='noise':
            subprocess.run(['sox','-R','sample.wav','noise.wav','synth','whitenoise','vol','0.008'],check=True)
            subprocess.run(['sox','-R','-m','sample.wav','noise.wav','mixed.wav'],check=True)
        subprocess.run(['sox','-R','mixed.wav' if variant=='noise' else 'sample.wav',
                        '-r','16000','-c','1',str(folder/(lang+'-'+variant+'.ogg'))],check=True)
