# mediabroken.py OUT FILE...: six damaged copies of each, the same every time (media.sh)
import os, random, sys
r = random.Random(7)
for f in sys.argv[2:]:
    d = open(f, 'rb').read()
    for k in range(6):
        b = bytearray(d)
        if k == 0: b = b[:len(b) // 2]
        elif k == 1: b = b[:r.randrange(16, 400)]
        elif k == 2:
            for _ in range(len(b) // 100): b[r.randrange(len(b))] = r.randrange(256)
        elif k == 3:
            for _ in range(40): b[r.randrange(min(len(b), 3000))] = r.choice((0, 255, 127, 128))
        elif k == 4:
            for _ in range(12): i = r.randrange(0, len(b) - 4); b[i:i + 4] = b'\xff\xff\xff\xf0'
        else:
            t = len(b) - 4000 if len(b) > 8000 else 0   # moov, cues: at the end
            for _ in range(60): b[r.randrange(t, len(b))] = r.randrange(256)
        open(os.path.join(sys.argv[1], '%d-%s' % (k, os.path.basename(f))), 'wb').write(b)
