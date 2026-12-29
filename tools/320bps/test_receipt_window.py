import threading
import unittest
from unittest.mock import patch

from paired import NS, observe_receipt, receipt_observers, wait_for


class ReceiptWindow(unittest.TestCase):
    def test_on_time_receipt_survives_long_workload(self):
        clock = [20*NS]
        with patch('paired.time.monotonic_ns', side_effect=lambda:clock[0]), patch('paired.read', return_value='18000'):
            with receipt_observers() as (pool, closing):
                result = pool.submit(observe_receipt, 'sender', 0, 0, 1000, 1010, False, threading.Event(), closing)
                # A completed observation can safely be collected after later sends.
                self.assertIsNone(result.exception(timeout=2))
                clock[0] = 1200*NS
                with self.assertRaises(TimeoutError):
                    wait_for('sender','ack0',901*NS)
                self.assertEqual(19000, result.result()['receipt_ms'])

    def test_adb_overrun_and_invalid_device_clock_fail_closed(self):
        for cold, deadline in [(False,901),(True,1500)]:
            for value, end in [('1', deadline*NS+1), ('-1', 10*NS), ('1500000',10*NS)]:
                with patch('paired.time.monotonic_ns', side_effect=[5*NS,end]), patch('paired.read', return_value=value):
                    with self.assertRaises(ValueError):
                        observe_receipt('sender',0,0,1000,1010,cold,threading.Event(),threading.Event())

    def test_last_receipt_keeps_shaper_live_until_conservative_bound(self):
        stop = threading.Event()
        with patch('paired.time.monotonic_ns', return_value=513326000000), \
                patch('paired.read', return_value='182130'), patch.object(stop,'wait',return_value=False) as wait:
            evidence = observe_receipt('sender',1,0,331139,331438,True,stop,threading.Event())
            self.assertEqual(182429, evidence['receipt_ms'])
            self.assertEqual(513326, evidence['observed_ms'])
            wait.assert_called_once_with(.242)
            wait.return_value = True
            with self.assertRaises(RuntimeError):
                observe_receipt('sender',1,0,331139,331438,True,stop,threading.Event())
