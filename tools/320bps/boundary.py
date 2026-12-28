"""Independent packet and byte totals from Android mangle rules. Never persist addresses."""
import re


def queue_counts(output, number, expected_rules):
    counts = []
    for line in output.splitlines():
        fields = line.split()
        if len(fields) < 3 or fields[2] != 'NFQUEUE':
            continue
        if not re.search(r'\bnum\s+' + str(number) + r'\b', line):
            raise ValueError('unexpected NFQUEUE rule')
        if not all(v.isdecimal() for v in fields[:2]):
            raise ValueError('need exact unsuffixed counters')
        counts.append(tuple(map(int, fields[:2])))
    if not counts or len(counts) != expected_rules:
        raise ValueError('missing or additional boundary rules')
    return dict(rules=len(counts), packets=sum(x[0] for x in counts), ip_bytes=sum(x[1] for x in counts))


def snapshot(adb, phone, rules):
    groups = {}
    for tool, rule in rules:
        if rule[-3] == 'NFQUEUE':
            key = tool, rule[0], int(rule[-1])
            groups[key] = groups.get(key, 0) + 1
    if {key[2] for key in groups} != {320, 321}:
        raise ValueError('need both hooks')
    result = []
    for (tool, chain, q), n in sorted(groups.items()):
        output = adb(phone, 'shell', tool, '-t', 'mangle', '-n', '-v', '-x', '-L', chain)
        result.append(dict(tool=tool, chain=chain, queue=q, **queue_counts(output, q, n)))
    return result


def closing_snapshot(read, arrivals):
    """Read while the shaper is running. Retry only for concurrent arrivals.

    Never select a snapshot based on whether the counters match. All events,
    including arrivals during ADB reads, must reconcile with the final sample.
    """
    for _ in range(4):
        before = arrivals()
        counts = read()
        if before == arrivals():
            break
    return counts


def reconcile(counters, events):
    for q in (320, 321):
        rules = [r for r in counters if r['queue'] == q]
        rows = [e for e in events if e['token'][0] == q]
        if not rules or not rows or len(rows) != sum(r['packets'] for r in rules):
            raise ValueError('packet counter mismatch')
        if sum(e['size'] for e in rows) != sum(r['ip_bytes'] for r in rules):
            raise ValueError('IP byte counter mismatch')
    if any(e['token'][0] not in (320, 321) for e in events):
        raise ValueError('unexpected queue')


def verify_app(counters, events):
    """Normal app hooks include owner, both DNS protocols and the IPv4 private gateway."""
    expected = {('iptables', 'INPUT', 321):3, ('iptables', 'OUTPUT', 320):4,
                ('ip6tables', 'INPUT', 321):2, ('ip6tables', 'OUTPUT', 320):3}
    if len(counters) != len(expected):
        raise ValueError('incomplete boundary snapshot')
    for row in counters:
        key = row['tool'], row['chain'], row['queue']
        if any(type(row[k]) is not int or row[k] < 0 for k in ('queue','rules','packets','ip_bytes')):
            raise ValueError('invalid kernel counter')
        if expected.pop(key, None) != row['rules']:
            raise ValueError('unexpected boundary hooks')
    reconcile(counters, events)
