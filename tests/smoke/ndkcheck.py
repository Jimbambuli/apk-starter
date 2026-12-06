#!/usr/bin/env python3
"""What io.github.jimbambuli.ahl.ndktest found missing (OUTDIR/*.log lines "NDKT missing ..."), compared with a list of known gaps with a reason
each. usage: ndkcheck.py LOG EXCEPTIONS [@EXPORTS] WORD... (the first words of the lines that count; EXPORTS: names of the form
Java_class_method that libraries export: such a method is found at its first call). A gap without a reason and a listed one that is no
gap (any more) fail.
EXCEPTIONS: "[reason]" lines, below each "group: name name ..."; a group is the line's words but the last (library, class)."""
import re
import sys


def mangled(name):
    """JNI: the exported name of a class or method."""
    return ''.join({'_': '_1', '.': '_'}.get(c, c if c.isalnum() else '_%05x' % ord(c)) for c in name)


def main():
    log, exceptions, words = sys.argv[1], sys.argv[2], sys.argv[3:]
    found, known, reason, exports = set(), {}, None, set()
    if words[0].startswith('@'):
        exports = {line.strip().split('__')[0] for line in open(words.pop(0)[1:])}
    for line in open(log, errors='replace'):
        m = re.match(r'NDKT (%s) (.*\S)' % '|'.join(words), line)
        if m and 'Java_%s' % '_'.join(mangled(x) for x in m.group(2).split()) not in exports:
            found.add(' '.join(m.groups()))
    for line in open(exceptions):
        line = line.split('#')[0].strip()
        if line.startswith('['):
            reason = line[1:-1]
        elif line:
            group, _, names = line.partition(':')
            if group.split()[0] in words:
                for n in names.split():
                    known[group + ' ' + n] = reason
    bad = 0
    for s in sorted(found - known.keys()):
        bad += 1
        print('FAIL no reason: ' + s)
    for s in sorted(known.keys() - found):
        bad += 1
        print('FAIL listed, but not missing: %s [%s]' % (s, known[s]))
    print('%s %d known gaps, %d problems' % ('FAIL' if bad else 'ok  ', len(known.keys() & found), bad))
    return bad != 0


sys.exit(main())
