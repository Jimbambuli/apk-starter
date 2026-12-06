#!/usr/bin/env python3
"""The NDK's public names by library, from the version scripts of an AOSP tree, as one C source per library with a table of weak
references to them (tests/apps/ndktest: a name the linker does not find is null there). usage: ndk-symbols.py AOSP OUTDIR ARCH"""
import os
import re
import sys

MAPS = """bionic/libc/libc bionic/libdl/libdl bionic/libm/libm frameworks/av/camera/ndk/libcamera2ndk
frameworks/av/media/libaaudio/src/libaaudio frameworks/av/media/ndk/libmediandk frameworks/base/media/native/midi/libamidi
frameworks/base/native/android/libandroid frameworks/base/native/graphics/jni/libjnigraphics
frameworks/native/libs/binder/ndk/libbinder_ndk frameworks/native/libs/nativewindow/libnativewindow
frameworks/native/opengl/libs/libEGL frameworks/native/opengl/libs/libGLESv1_CM frameworks/native/opengl/libs/libGLESv2
frameworks/native/opengl/libs/libGLESv3 frameworks/native/vulkan/libvulkan/libvulkan frameworks/wilhelm/src/libOpenMAXAL
frameworks/wilhelm/src/libOpenSLES system/core/libsync/libsync system/logging/liblog/liblog libnativehelper/libnativehelper
external/icu/libicu/libicu external/zlib/libz packages/modules/NeuralNetworks/runtime/libneuralnetworks""".split()
ARCHES = {'arm', 'arm64', 'x86', 'x86_64', 'riscv64'}


def omitted(tags, arch):
    """Not for apps on this architecture."""
    tags = set(tags)
    return bool(tags & {'platform-only', 'apex', 'llndk', 'systemapi', 'vendorapi', 'future', 'introduced=future'}
                or tags & ARCHES and arch not in tags)


def names(path, arch):
    out, version, vtags, public = set(), None, [], True
    for line in open(path):
        body, _, tags = line.partition('#')
        body, tags = body.strip(), tags.split()
        if body.endswith('{'):
            version, vtags, public = body[:-1].strip(), tags, True
        elif body.startswith('}'):
            version = None
        elif body in ('global:', 'local:'):
            public = body == 'global:'
        elif version and public and body.endswith(';') and body != '*;' and not re.search('PRIVATE|PLATFORM', version):
            if not omitted(vtags, arch) and not omitted(tags, arch) and not re.search('[*:]', body):   # C++ patterns: the platform's
                out.add(body[:-1])
    return sorted(out)


aosp, out, arch = sys.argv[1:]
for m in MAPS:
    lib, syms = os.path.basename(m), names(os.path.join(aosp, m + '.map.txt'), arch)
    with open(os.path.join(out, lib + '.c'), 'w') as f:
        for i, s in enumerate(syms):
            f.write('extern char s%d[] __asm__("%s") __attribute__((weak));\n' % (i, s))
        f.write('const char *const t_names[] = {%s, 0};\nvoid *const t_addrs[] = {%s};\n' % (
            ', '.join('"%s"' % s for s in syms), ', '.join('s%d' % i for i in range(len(syms)))))
