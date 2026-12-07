#!/bin/bash
# build.sh AOSP OUT: (probe HAL2) tone.cpp as a glibc host program with the flags of AOSP's host build (as the tree builds
# android.hardware.audio.core-V4-ndk for linux_glibc), against the host libraries of the built tree AOSP; OUT/tone.
# At run time it takes the host libraries of the device world (TREE/device/host/lib64, LD_LIBRARY_PATH).
A=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); S=$(dirname $(readlink -f $0)); cd $A
G=out/soong/.intermediates L=out/host/linux-x86/lib64 GT=prebuilts/gcc/linux-x86/host/x86_64-linux-glibc2.17-4.8
CLD=$(ls -d prebuilts/clang/host/linux-x86/clang-r* | sort | tail -1); CL=$CLD/bin/clang++
F="-fPIC -m64 --gcc-toolchain=$GT --sysroot $GT/sysroot -target x86_64-linux-gnu -O2 -DANDROID -DNDEBUG -D__ANDROID_UNAVAILABLE_SYMBOLS_ARE_WEAK__ -DBINDER_STABILITY_SUPPORT -std=gnu++20 -fno-rtti -fno-exceptions -nostdinc++ -Wall"
I="-I$CLD/include/x86_64-unknown-linux-gnu/c++/v1 -I$CLD/include/c++/v1"
for d in frameworks/native/libs/binder/ndk/include_cpp frameworks/native/libs/binder/ndk/include_ndk frameworks/native/libs/binder/ndk/include_platform \
  frameworks/native/libs/binder/include system/libbase/include system/core/libutils/include system/core/libutils/binder/include \
  system/core/libcutils/include system/logging/liblog/include system/core/include system/libfmq/include system/libfmq/base; do I="$I -I$d"; done
for g in system/hardware/interfaces/media/android.media.audio.common.types-V4 system/hardware/interfaces/media/android.media.audio.eraser.types-V1 \
  hardware/interfaces/audio/aidl/android.hardware.audio.common-V4 hardware/interfaces/common/aidl/android.hardware.common-V2 \
  hardware/interfaces/common/fmq/aidl/android.hardware.common.fmq-V1 hardware/interfaces/audio/aidl/android.hardware.audio.effect-V3 \
  hardware/interfaces/audio/aidl/android.hardware.audio.core.sounddose-V3 hardware/interfaces/audio/aidl/android.hardware.audio.core-V4; do
  I="$I -I$G/$g-ndk-source/gen/include"; done
I="$I -I$(ls -d $G/frameworks/native/libs/binder/libbinder/linux_glibc_x86_64_static/gen/aidl | head -1)"
$CL $F $I -c $S/tone.cpp -o $O/tone.o || exit 1
$CL -m64 --gcc-toolchain=$GT --sysroot $GT/sysroot -target x86_64-linux-gnu -B$GT/lib/gcc/x86_64-linux/4.8.3 -L$GT/lib/gcc/x86_64-linux/4.8.3 \
  -L$GT/x86_64-linux/lib64 -fuse-ld=lld -nostdlib++ -o $O/tone $O/tone.o -L$L -Wl,-rpath-link,$L \
  -l:android.hardware.audio.core-V4-ndk.so -l:android.media.audio.common.types-V4-ndk.so -l:android.hardware.common.fmq-V1-ndk.so \
  -l:android.hardware.common-V2-ndk.so -lfmq -lbinder_ndk -lbinder -lutils -llog -lbase -lcutils -l:libc++.so -lpthread -lm || exit 1
echo "built $O/tone"
