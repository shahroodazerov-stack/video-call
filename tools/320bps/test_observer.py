import unittest

from observer import frame_metadata


class FrameObservation(unittest.TestCase):
    def test_only_size_class_and_session(self):
        self.assertEqual(frame_metadata(b'<12/M/311', 5),
                         dict(direction='in', session=12, kind='message', protobuf_bytes=311, gateway_ms=5))
        self.assertEqual(frame_metadata(b'>12/E/4', 8)['kind'], 'empty')
        self.assertEqual(frame_metadata(b'>12/A/72', 9)['kind'], 'peer_receipt')
        for invalid in (b'<1/K/1', b'>1/E/0', b'<42/A/20extra', b'<1/M/1\n', b'>0/E/8'):
            with self.assertRaises(ValueError):
                frame_metadata(invalid, 0)
