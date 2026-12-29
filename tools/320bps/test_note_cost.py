"""Host HTTP/1.1 request sizes. Excludes TLS, IP, responses, authentication and connection setup."""
import base64
import hashlib
import http.client
import json
import unittest


class Counter(http.client.HTTPConnection):
    """Intercept serialized HTTP bytes before socket I/O. No connection or secret is used."""
    def __init__(self):
        super().__init__('chat.example')
        self.size = 0

    def send(self, data):
        self.size += len(data)


def checksum(data):
    return 'sha256 ' + base64.b64encode(hashlib.sha256(data).digest()).decode()


def measure(length, interval):
    # One note header and GCM tag are already included in length.
    data = bytes(i % 251 for i in range(length))
    url = '/v1/media/uploads/' + '0' * 26
    base = {'Tus-Resumable': '1.0.0'}
    if interval:
        base.update({'Aether-Checkpoint': 'v1', 'Aether-Object-Checksum': checksum(data)})
    head = Counter()
    head.request('HEAD', url, headers=base)
    step = interval or 65536
    writes = []
    for start in range(0, length, step):
        part = data[start:start + step]
        headers = dict(base, **{'Upload-Offset': '0', 'Upload-Checksum': checksum(part),
                                'Content-Type': 'application/offset+octet-stream'})
        if interval:
            headers['Aether-Prefix'] = str(start)
        patch = Counter()
        patch.request('PATCH', url, part, headers)
        writes.append((len(part), patch.size))
    # Force a cut immediately before each possible body byte in turn. HEAD reconciles the prefix.
    wasted = [head.size + wire - n + cut for n, wire in writes for cut in range(n)]
    return dict(object_bytes=length, interval=interval or 'whole', patches=len(writes),
                request_bytes=head.size + sum(w for _, w in writes),
                worst_request=max(w for _, w in writes),
                mean_extra_one_cut=round(sum(wasted) / length, 1),
                worst_extra_one_cut=max(wasted))


def results():
    return [measure(length, interval) for length in (1022, 1772, 6022, 10522)
            for interval in (256, 512, 1024, 4096, None)]


class CheckpointCost(unittest.TestCase):
    def test_tradeoff(self):
        for row in results():
            length = row['object_bytes']
            self.assertGreater(row['request_bytes'], length)
            if row['interval'] == 'whole':
                self.assertEqual(row['patches'], 1)
                self.assertEqual(row['worst_extra_one_cut'], row['request_bytes'] - 1)
            else:
                n = row['interval']
                self.assertEqual(row['patches'], (length + n - 1) // n)
                self.assertLess(row['worst_request'], n + 512)


if __name__ == '__main__':
    print(json.dumps(results(), indent=2))
