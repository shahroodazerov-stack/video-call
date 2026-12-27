"""Aggregate IP FIFO. Time is integer monotonic nanoseconds since profile activation."""
import collections
import json
import random
import time
from pathlib import Path

NS = 10**9
ROOT = Path(__file__).resolve().parent
CONTRACT = json.loads((ROOT / 'contract.json').read_bytes())


class Link:
    def __init__(self, seed, direction, profile='S320'):
        self.profile = CONTRACT['profiles'][profile]
        self.rng = random.Random(f'{seed}/{direction}')
        self.queue = collections.deque()
        self.flight = collections.deque()
        self.used = self.now = 0
        self.totals = collections.Counter()

    def cutoff(self, t):
        p = self.profile
        if not p['offline_s']:
            return float('inf')
        cycle = NS * (p['online_s'] + p['offline_s'])
        return t - t % cycle + NS * p['online_s']

    def advance(self, now, emit):
        if now < self.now:
            raise ValueError('clock regression')
        self.now = now
        while self.queue and self.queue[0]['end'] <= now:
            e = self.queue.popleft()
            self.used -= e['size']
            self.totals['service_ns'] += e['end'] - e['start']
            if e['end'] >= e['cutoff']:
                self.finish(e, 'blackout', emit)
            elif self.rng.random() < self.profile['loss']:
                self.finish(e, 'random', emit)
            else:
                self.flight.append(e)
        while self.flight:
            e = self.flight[0]
            if min(e['due'], e['cutoff']) > now:
                break
            self.flight.popleft()
            self.finish(e, 'blackout' if now >= e['cutoff'] else 'delivered', emit)

    def finish(self, e, cause, emit):
        self.totals[cause] += e['size']
        emit(e, cause, self.now)

    def offer(self, now, size, token, emit):
        if not 20 <= size <= 65575:
            raise ValueError('invalid IP length')
        self.advance(now, emit)
        self.totals['offered'] += size
        e = dict(arrival=now, size=size, token=token, cutoff=self.cutoff(now))
        if now >= e['cutoff']:
            return self.finish(e, 'blackout', emit)
        if self.used + size > CONTRACT['queue_ip_bytes']:
            return self.finish(e, 'overflow', emit)
        rate = self.profile['bps']
        start = self.queue[-1]['end'] if self.queue else now
        cost = (size * 8 * NS + rate - 1) // rate if rate else 0
        end = min(e['cutoff'], start + cost)
        e.update(start=start, end=end, due=end + (self.profile['rtt_ms'] or 0) * 500000)
        self.used += size
        self.queue.append(e)

    def cancel(self, now, emit):
        self.advance(now, emit)
        for queue in (self.queue, self.flight):
            while queue:
                self.finish(queue.popleft(), 'cancelled', emit)
        self.used = 0


def calibrate():
    """Wall-clock timer calibration only. No socket, app or route claims."""
    start = time.monotonic_ns()
    links = [Link(32001, d, 'Clean320') for d in ('up', 'down')]
    samples = []

    def observe(e, cause, now):
        if cause != 'delivered' or now < e['due'] or now - e['due'] > NS // 5:
            raise ValueError('calibration failed')
        samples.append([e['token'], e['size'], e['due'], now])

    for link, d in zip(links, ('up', 'down')):
        for size in (400, 1200):
            link.offer(time.monotonic_ns() - start, size, d, observe)
    while len(samples) < 4:
        for link in links:
            link.advance(time.monotonic_ns() - start, observe)
        time.sleep(.005)
    print(json.dumps(samples))


if __name__ == '__main__':
    calibrate()
