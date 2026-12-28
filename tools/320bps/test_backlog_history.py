import unittest

from backlog import check_histories


class RestartHistory(unittest.TestCase):
    def test_urgent_position_can_vary_but_ordinary_order_must_agree(self):
        expected = [str(i) for i in range(21)]
        urgent_first = [expected[-1]] + expected[:-1]
        check_histories(expected, [expected, urgent_first])
        check_histories(expected, [expected[::-1], urgent_first[::-1]])
        swapped = expected.copy()
        swapped[0], swapped[1] = swapped[1], swapped[0]
        for invalid in (expected[:-1], expected+expected[:1], swapped, expected[::-1]):
            with self.assertRaises(ValueError):
                check_histories(expected, [expected, invalid])
        with self.assertRaises(ValueError):
            check_histories(expected, [swapped, swapped])
