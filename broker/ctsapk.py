#!/usr/bin/env python3
# ctsapk.py IN.apk OUT.apk JAR...: IN with the code of the platform's optional test libraries (uses-library android.test.*, which we have not)
# as further classesN.dex; to be signed again
import shutil, sys, zipfile
src, dst, jars = sys.argv[1], sys.argv[2], sys.argv[3:]
shutil.copyfile(src, dst)
with zipfile.ZipFile(dst, 'a') as z:
    n = sum(1 for i in z.namelist() if i.startswith('classes') and i.endswith('.dex'))
    for j in jars:
        with zipfile.ZipFile(j) as y:
            for d in sorted(i for i in y.namelist() if i.startswith('classes') and i.endswith('.dex')):
                n += 1
                z.writestr('classes%d.dex' % n, y.read(d), zipfile.ZIP_DEFLATED)
