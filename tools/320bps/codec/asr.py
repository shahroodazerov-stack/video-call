"""Offline host diagnostic. Synthetic fixtures only, no user audio or network."""
import json
import socket
import subprocess
import time
from pathlib import Path
from vosk import KaldiRecognizer, Model, SetLogLevel


def distance(ref, hyp):
    row = list(range(len(hyp)+1))
    for i, token in enumerate(ref,1):
        prev, row = row, [i]
        for j, word in enumerate(hyp,1):
            row.append(min(prev[j]+1,row[-1]+1,prev[j-1]+int(token!=word)))
    return row[-1]


if __name__=='__main__':
    if any(name!='lo' for _,name in socket.if_nameindex()):
        raise RuntimeError('must run in an isolated network namespace')
    SetLogLevel(-1)
    for lang,voice,reference in [
            ('en','en-us','please tell sara i am safe do not call me at five'),
            ('fa','fa','سلام من خوب هستم لطفا ساعت پنج تماس نگیر')]:
        directory, = Path('models').glob('vosk-model-small-'+lang+'-*')
        wav = subprocess.check_output(['espeak-ng','-v',voice,'-s','130','--stdout',reference])
        pcm = subprocess.check_output(['sox','-t','wav','-','-t','s16','-r','16000','-c','1','-'],input=wav)
        start = time.monotonic()
        cpu = time.process_time()
        model = Model(str(directory))
        recognizer = KaldiRecognizer(model,16000)
        parts = []
        for off in range(0,len(pcm),4000):
            if recognizer.AcceptWaveform(pcm[off:off+4000]):
                parts.append(json.loads(recognizer.Result())['text'])
        parts.append(json.loads(recognizer.FinalResult())['text'])
        result = ' '.join(parts).strip()
        print(json.dumps(dict(layer='synthetic_host',language=lang,seconds=len(pcm)/32000,
                              cpu_s=time.process_time()-cpu,wall_s=time.monotonic()-start,
                              reference_words=len(reference.split()),decoded_words=len(result.split()),
                              edits=distance(reference.split(),result.split()),review_bytes=len(result.encode()),
                              corrected_bytes=len(reference.encode()),pcm_bytes=len(pcm))))
        if not result:
            raise ValueError('empty recognition')
