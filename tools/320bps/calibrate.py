"""Independent idle, serialization, random-loss and blackout checks using monotonic wall time."""
from collections import Counter
import json
import time
from link import Link, NS
from verify import require


def run():
    base = time.monotonic_ns()
    events = []
    clean = [Link(77, d, 'Clean320') for d in ('up','down')]
    impaired = [Link(77, d) for d in ('up','down')]

    def capture(e,cause,when):
        events.append(dict(e,cause=cause,when=when))

    def tick():
        for pipe in clean+impaired:
            pipe.advance(time.monotonic_ns()-base,capture)

    def until(t):
        while (remaining := t-(time.monotonic_ns()-base)) > 0:
            tick()
            time.sleep(min(.003,remaining/NS))
        tick()

    def offer(pipe, token, n):
        pipe.offer(time.monotonic_ns()-base, n, token, capture)

    until(NS)
    for d,pipe in enumerate(clean):
        offer(pipe, f'idle{d}',400)
        offer(pipe, f'backlog{d}',1200)
    for d,pipe in enumerate(impaired):
        offer(pipe, f'long{d}',1200)
        offer(pipe, f'flight{d}',520)
        offer(pipe, f'service{d}',400)
        offer(pipe, f'queued{d}',400)
        offer(pipe, f'overflow{d}',2000)
    until(46*NS)
    for d,pipe in enumerate(impaired):
        offer(pipe, f'offline{d}',400)
    until(60*NS)
    for d,pipe in enumerate(impaired):
        offer(pipe,f'restored{d}',400)
    until(73*NS)
    by_id = {row['token']:row for row in events}
    require(len(by_id)==len(events)==18,'missing observations')
    for d in range(2):
        idle = by_id[f'idle{d}']
        second = by_id[f'backlog{d}']
        restored = by_id[f'restored{d}']
        require(idle['start']==idle['arrival'] and second['start']==idle['end'],'idle or backlog credit')
        for item,cost in [(idle,10),(second,30),(restored,10)]:
            require(item['end']-item['start']==cost*NS,'rate')
            require(item['when']>=item['end'],'early completion')
            if item['cause']=='delivered':
                require(0<=item['when']-item['end']-2500000000<200000000,'propagation')
        require(idle['cause']==second['cause']=='delivered','clean erasure')
        require(restored['start']==restored['arrival']>=60*NS,'blackout credit')
        for name in ('service','queued','offline'):
            require(by_id[f'{name}{d}']['cause']=='blackout', 'survived blackout')
        require(by_id[f'flight{d}']['cause'] in ('random','blackout'),'late flight')
        require(by_id[f'overflow{d}']['cause']=='overflow','queue too large')
    return dict(layer='host timers',delivery_counts=Counter(e['cause'] for e in events),
                observations=[{k:v for k,v in e.items() if k!='cutoff'} for e in events])


if __name__=='__main__':
    print(json.dumps(run(),allow_nan=False))
