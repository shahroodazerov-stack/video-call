import unittest

from backlog import check_histories, verify_deadlines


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

    def test_recovery_after_restoration_cannot_count_as_impaired_delivery(self):
        summary = dict(offline_ms=300000,ordinary_ms=[1800000]*20,urgent_ms=240000,
                       media_digest_ok=True,reopened_both=True)
        events = [dict(event=name,elapsed_ms=i*75000) for i,name in enumerate(
            ['blocked','queued','stopped','restarted','restoring'])]
        events[1].update(unique=21,bulk=True)
        events[4].update(offline_ms=300000)
        events.append(dict(event='observed',index=20,latency_ms=240000,elapsed_ms=540000))
        events.extend(dict(event='observed',index=i,latency_ms=1800000,elapsed_ms=2100000) for i in range(20))
        events.append(dict(event='healthy_restored',elapsed_ms=2100000))
        verify_deadlines(summary, events)
        for bad in (events[:5]+events[6:], events[:-1]+events[-2:], events[:-2]+events[-2:][::-1],
                    events[:5]+[dict(events[5],latency_ms=240001)]+events[6:]):
            with self.assertRaises(ValueError):
                verify_deadlines(summary, bad)
