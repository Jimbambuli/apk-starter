#!/usr/bin/env python3
# windowshot.py PNG RRGGBB: the areas of a screenshot that show the colour RRGGBB (within 8 per channel), each as
# "area X Y W H" (pixels; areas smaller than 32x32 left out), then "areas N". tests/smoke/window.sh: an app's windows
# on the test session's desktop.
import sys
from PIL import Image

im = Image.open(sys.argv[1]).convert("RGB")
want = tuple(int(sys.argv[2][i:i + 2], 16) for i in (0, 2, 4))
S = 8   # cells of 8x8 pixels: a cell counts when most of its pixels have the colour
w, h = im.size[0] // S, im.size[1] // S
px = im.load()
cell = [[sum(all(abs(a - b) <= 8 for a, b in zip(px[x * S + i, y * S + j], want)) for i in range(0, S, 2) for j in range(0, S, 2)) >= 12
         for x in range(w)] for y in range(h)]
seen, areas = set(), []
for y0 in range(h):
    for x0 in range(w):
        if not cell[y0][x0] or (x0, y0) in seen: continue
        todo, box = [(x0, y0)], [x0, y0, x0, y0]
        seen.add((x0, y0))
        while todo:
            x, y = todo.pop()
            box = [min(box[0], x), min(box[1], y), max(box[2], x), max(box[3], y)]
            for n in ((x + 1, y), (x - 1, y), (x, y + 1), (x, y - 1)):
                if 0 <= n[0] < w and 0 <= n[1] < h and cell[n[1]][n[0]] and n not in seen: seen.add(n); todo.append(n)
        bw, bh = (box[2] - box[0] + 1) * S, (box[3] - box[1] + 1) * S
        if bw >= 32 and bh >= 32: areas.append((box[0] * S, box[1] * S, bw, bh))
for a in areas: print("area %d %d %d %d" % a)
print("areas %d" % len(areas))
