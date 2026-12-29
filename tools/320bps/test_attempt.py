import unittest

from attempt import peak_offered, traffic_breakdown, transport_observation


class OfferedTraffic(unittest.TestCase):
    def test_h3_requires_both_directions_and_the_impaired_negotiation(self):
        events = [dict(event='warmup',protocol=['h2','h3'])]
        packets = [dict(token=[q,i],traffic='gateway_udp',cause='delivered') for i,q in enumerate((320,321))]
        self.assertTrue(transport_observation(events,packets,1)['warm_h3_with_udp'])
        self.assertFalse(transport_observation(events,packets,0)['warm_h3_with_udp'])
        self.assertFalse(transport_observation([],packets,1)['warm_h3_with_udp'])
        packets[0]['cause'] = 'random'
        self.assertFalse(transport_observation(events,packets,1)['warm_h3_with_udp'])


    def test_rolling_peaks_include_drops_and_keep_directions_separate(self):
        trace = [dict(arrival=t, size=s, token=[q, i], cause='blackout')
                 for i, (t, s, q) in enumerate([
                     (1_100_000_000, 60, 320), (900_000_000, 60, 320),
                     (1_000_000_000, 60, 320), (2_100_000_000, 400, 320),
                     (1_000_000_000, 500, 321)])]
        self.assertEqual(peak_offered(trace, 320), dict(packets=3, bytes=400))
        self.assertEqual(peak_offered(trace, 321), dict(packets=1, bytes=500))
        self.assertEqual(peak_offered([], 320), dict(packets=0, bytes=0))

    def test_repeated_ranges_include_lost_attempts(self):
        trace = [dict(arrival=i, token=[q,i], flow=f, span=span, tcp=kind, size=size)
                 for i,(q,f,span,kind,size) in enumerate([
                     (320,1,1,'data',110), (320,1,0,'control',40), (320,1,1,'data',120),
                     (321,1,1,'data',110), (320,2,1,'data',110)])]
        frames = [dict(session=1,direction='in',kind='sync',protobuf_bytes=8)] * 2
        report = traffic_breakdown(trace[::-1],frames,2)
        self.assertEqual(report['offered_per_display'],245)
        self.assertEqual(report['ip_by_direction_flow']['up/1'],
                         dict(data=230, control=40, repeated_data=120, offered=270))
        self.assertEqual(report['gateway_by_session_direction_kind']['1/in/sync'],
                         dict(frames=2, protobuf_bytes=16))
        self.assertIsNone(traffic_breakdown(trace,[],0)['offered_per_display'])
