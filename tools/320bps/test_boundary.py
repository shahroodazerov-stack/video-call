import unittest

from boundary import closing_snapshot, queue_counts, reconcile, snapshot


class BoundaryTest(unittest.TestCase):
    def test_capture_continues_through_read_and_retries_are_bounded(self):
        serial = iter([0, 1, 1, 1])
        reads = iter(['during arrival', 'stable'])
        self.assertEqual(closing_snapshot(lambda: next(reads), lambda: next(serial)), 'stable')
        changing = iter(range(8))
        samples = iter(range(1, 5))
        self.assertEqual(closing_snapshot(lambda: next(samples), lambda: next(changing)), 4)
        # A quiet mismatch must fail reconciliation without shopping for a match.
        wrong = closing_snapshot(lambda: [], lambda: 2)
        with self.assertRaises(ValueError):
            reconcile(wrong, [dict(token=[320, 1], size=100)])

    def test_rules(self):
        line = ' 2 1600 NFQUEUE udp -- * * 0.0.0.0/0 0.0.0.0/0 NFQUEUE num 320\n'
        self.assertEqual(queue_counts(line * 2, 320, 2), dict(rules=2, packets=4, ip_bytes=3200))
        for bad in ('', line * 2, line.replace('320','321'), line.replace('1600','2K')):
            with self.assertRaises(ValueError):
                queue_counts(bad, 320, 1)

    def test_directions_and_lost_packets(self):
        rules = [('iptables', [chain,'-j','NFQUEUE','--queue-num',q])
                 for chain,q in [('INPUT','321'),('OUTPUT','320')]]
        def adb(*args):
            return '1 400 NFQUEUE udp -- * * any any NFQUEUE num ' + ('321' if args[-1]=='INPUT' else '320')
        counts = snapshot(adb, 'phone', rules)
        rows = [dict(token=[q,1], size=400, cause='random') for q in (320,321)]
        reconcile(counts, rows)
        for bad in (rows[:1], rows*2, [rows[0], rows[0]], [rows[0], dict(rows[1],size=399)]):
            with self.assertRaises(ValueError):
                reconcile(counts,bad)
