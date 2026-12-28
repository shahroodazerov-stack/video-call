import unittest

from attempt import peak_offered


class OfferedTraffic(unittest.TestCase):
    def test_rolling_peaks_include_drops_and_keep_directions_separate(self):
        trace = [dict(arrival=t, size=s, token=[q, i], cause='blackout')
                 for i, (t, s, q) in enumerate([
                     (1_100_000_000, 60, 320), (900_000_000, 60, 320),
                     (1_000_000_000, 60, 320), (2_100_000_000, 400, 320),
                     (1_000_000_000, 500, 321)])]
        self.assertEqual(peak_offered(trace, 320), dict(packets=3, bytes=400))
        self.assertEqual(peak_offered(trace, 321), dict(packets=1, bytes=500))
        self.assertEqual(peak_offered([], 320), dict(packets=0, bytes=0))
