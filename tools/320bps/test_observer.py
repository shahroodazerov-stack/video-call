import unittest
import json
import os
from pathlib import Path
import socket
import tempfile
import time
from unittest.mock import patch

from observer import frame_metadata, gateway


class FrameObservation(unittest.TestCase):
    def test_only_size_class_and_session(self):
        self.assertEqual(frame_metadata(b'<12/M/311', 5),
                         dict(direction='in', session=12, kind='message', protobuf_bytes=311, gateway_ms=5))
        self.assertEqual(frame_metadata(b'>12/E/4', 8)['kind'], 'empty')
        self.assertEqual(frame_metadata(b'>12/A/72', 9)['kind'], 'peer_receipt')
        for invalid in (b'<1/K/1', b'>1/E/0', b'<42/A/20extra', b'<1/M/1\n', b'>0/E/8'):
            with self.assertRaises(ValueError):
                frame_metadata(invalid, 0)

    def test_quic_stages_cannot_become_mailbox_events(self):
        stages = ['direct_tls','late_hello','quic_records','quic_initial','quic_negotiated','quic_setup_failed','h3_stream','h3_other']
        with tempfile.TemporaryDirectory() as temp:
            folder = Path(temp)
            address = str(folder/'observer')
            with patch.dict(os.environ, S320_OBSERVER=address), gateway(folder,time.monotonic_ns()):
                with socket.socket(socket.AF_UNIX,socket.SOCK_DGRAM) as sender:
                    for name in stages:
                        sender.sendto(name.encode(),address)
                    limit = time.monotonic()+2
                    while time.monotonic()<limit and len((folder/'setup.jsonl').read_bytes().splitlines())<len(stages):
                        time.sleep(.01)
            self.assertEqual(stages,[json.loads(row)['stage'] for row in (folder/'setup.jsonl').read_bytes().splitlines()])
            self.assertEqual(b'', (folder/'mailbox.jsonl').read_bytes())
