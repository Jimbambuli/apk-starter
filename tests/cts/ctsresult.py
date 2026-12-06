#!/usr/bin/env python3
# ctsresult.py PACKAGE INSTRUMENT-OUTPUT RESULTS: the tests of one `am instrument -r` run, appended to RESULTS; prints "crashed TEST" if one
#   ended the process
# ctsresult.py compare RESULTS EXCEPTIONS: against the expected failures (lines: class#method REASON under [reason] heads): exit 1 for a
#   failure that is not listed or a listed one that passes; parameterized tests count under their method
import re, sys

def main():
    if sys.argv[1] == 'compare': return compare(sys.argv[2], sys.argv[3])
    pkg, out, res = sys.argv[1:4]
    cur, started, done, finished, crashed = {}, None, [], False, None
    key = None
    for l in open(out, errors='replace'):
        l = l.rstrip('\n')
        m = re.match(r'INSTRUMENTATION_STATUS: (\w+)=(.*)', l)
        if m: key = m[1]; cur[key] = m[2]; continue
        m = re.match(r'INSTRUMENTATION_STATUS_CODE: (-?\d+)', l)
        if m:
            code = int(m[1]); name = '%s#%s' % (cur.get('class'), cur.get('test'))
            if code == 1: started = name
            elif code in (-1, -2) and cur.get('test', 'null') == 'null': done.append(('FAIL', 'loading:' + cur.get('class', ''))); started = None   # a class that does not load
            elif 'test' in cur:
                done.append(({0: 'ok', -3: 'skip', -4: 'skip'}.get(code, 'FAIL'), name)); started = None
            cur = {}; key = None; continue
        if l.startswith('INSTRUMENTATION_CODE: -1'): finished = True
        # the runner reported the crash as the test's failure (in a callback, not in the test's thread): the run ended there too
        if l.startswith('INSTRUMENTATION_RESULT: shortMsg=Process crashed') and not started and done: crashed = done[-1][1]
        if key: cur[key] += '\n' + l
    if started: done.append(('crash', started)); print('crashed', started)
    elif crashed: print('crashed', crashed)
    if not done and not finished: done.append(('FAIL', 'run'))
    with open(res, 'a') as f:
        for r, n in done: f.write('%s %s %s\n' % (r, pkg, n))

def base(n): return re.sub(r'\[.*', '', n)

def compare(res, exc):
    known = {}
    reason = None
    for l in open(exc):
        l = l.strip()
        if not l or l.startswith('#'): continue
        if l.startswith('['): reason = l; continue
        known[l.split()[0]] = reason
    results = {}
    for l in open(res):
        r, p, n = l.rstrip('\n').split(' ', 2)
        n = base(n)
        worst = {'ok': 1, 'skip': 0, 'FAIL': 2, 'crash': 3}
        if n not in results or worst[r] > worst[results[n]]: results[n] = r
    bad = 0
    for n, r in sorted(results.items()):
        if r in ('FAIL', 'crash') and n not in known: print('FAIL', r, n); bad += 1
        if r == 'ok' and n in known: print('FAIL listed, but passes:', n, known[n]); bad += 1
    count = {k: sum(1 for r in results.values() if r == k) for k in ('ok', 'skip', 'FAIL', 'crash')}
    listed = sum(1 for n, r in results.items() if n in known and r in ('FAIL', 'crash'))
    print('cts: %d passed, %d skipped, %d known failures (%s), %d problems' % (count['ok'], count['skip'], listed, 'data/cts-exceptions.txt', bad))
    return 1 if bad else 0

sys.exit(main())
