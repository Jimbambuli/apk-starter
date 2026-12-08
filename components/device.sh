# The device world (AHL draft 7.1 §18, variant A): /system, /vendor and /apex of the device build (bionic x86_64) for the
# device-ART path (broker/device-world.sh). Only what data/device-modules.txt installs (the install closure in the ninja
# graph: the product directory is shared by every build of the tree, leftovers of other builds stay out, see aosp.sh
# device_world), without 32-bit files (no 32 bit); APEX packages unpacked as apexd activates them, apex/apex-info-list.xml;
# init's role at build time: linker configuration (the host linkerconfig with this world as root) plus the real paths of the
# world in a Flatpak (/app/ahl/device: the linker checks namespaces at the library's realpath, bionic linker.cpp:1217, but
# compares permitted paths without resolving them, linker_config.cpp:592; FW1). The composer3 service with the Wayland
# bridge (aosp.sh HWC3: not installable, goldfish is not an exported namespace) and its vendor libraries come from the
# intermediates. The broker's natives for bionic: libahl_d_rt (rpc/Android.bp) and libahl_d_zygote (broker/jni/zygote.c),
# libahl_d_wlfocus (broker/jni/wlfocus.c: libc only, the apps' Wayland proxies), public libraries of the default namespace as
# libandroid_runtime is; libahl_d_prio (broker/jni/prio_device.c), preloaded.
DEPS="aosp"
LUNCH=ahl_x86_64-bp4a-userdebug   # the product of the tree $X (aosp.sh): every m in the tree has the same environment (aosp_env)
FLATPAK_ROOT=/app/ahl/device   # where the Flatpak has this world (flatpak/io.github.Jimbambuli.ApkStarter.yml)
HWC3=out/soong/.intermediates/device/generic/goldfish/hals/hwc3/android.hardware.graphics.composer3-service.ranchu/android_vendor_x86_64/android.hardware.graphics.composer3-service.ranchu
keytext() {
  echo "lunch $LUNCH"; echo "root $FLATPAK_ROOT"
  meson --version; ninja --version; python3 -c 'import mako; print("mako", mako.__version__)'   # Mesa's Venus driver (mesa_venus)
  hashfiles data/device-modules.txt data/aosp-font-targets.txt data/ahl_audio_hal.rc data/ahl_audio_hal.xml data/ahl_audio_effect_hal.rc data/ahl_audio_effect_hal.xml data/seccomp broker/jni/zygote.c broker/jni/zygote_device.c broker/jni/prio_device.c broker/jni/zygote_child_device.c broker/jni/owner_device.c broker/jni/ahlpath.c broker/jni/wlfocus.c broker/jni/appzygote_device.c broker/jni/seal.h broker/jni/resolv_device.c data/ahl_resolv.rc \
    aosp/vendor/ahl/appconfig
}
build() {
  # the tree: bau's AOSP queue holds its lock (queue_enter)
  # the tree as the aosp component leaves it (another branch may have built in between): series and vendor/ahl
  ( source $R/components/aosp.sh; apply_series )
  local d; for d in $R/aosp/vendor/ahl/*/; do mkdir -p $X/vendor/ahl/$(basename $d); rsync -rlc --delete $d $X/vendor/ahl/$(basename $d)/; done
  # modules, and files of the make part of the build that no module's install brings (system/..., vendor/...: the product's paths)
  local mods=$(sed 's/#.*//' $R/data/device-modules.txt | xargs | sed -E 's#(^| )((system|vendor)/)#\1out/target/product/ahl_x86_64/\2#g')
  mods="$mods $(cat $R/data/aosp-font-targets.txt | xargs)"   # the system fonts (Typeface: system_server's and the apps' font map)
  ( source $R/components/aosp.sh; cd $X && aosp_env && source build/envsetup.sh >/dev/null && lunch $LUNCH >/dev/null \
    && nice -n 19 ionice -c3 m -j$(nproc) $mods $HWC3 out/host/linux-x86/bin/linkerconfig deapexer debugfs_static fsck.erofs conv_linker_config out/host/linux-x86/bin/ahl_audio_hal out/host/linux-x86/bin/ahl_desktop_bridge out/host/linux-x86/bin/ahl_rpcbinder ahl_apptone ahl_mediaplay \
    && get_build_var PRODUCT_EXTRA_STUB_LIBRARIES > $OUT/.extra_stubs) > $LOG.m 2>&1 \
    || { tail -30 $LOG.m | grep -E 'FAILED|error' | head; return 1; }
  local PO=$X/out/target/product/ahl_x86_64 HX=$X/out/host/linux-x86 I=$X/out/soong/.intermediates rel=out/target/product/ahl_x86_64 f l
  # the install closure of the modules: their installed files and all they install along. `ninja -t inputs` does not list
  # them (it prints the inputs of non-phony edges only, and an installed file is an input of the module's phony target), so
  # walk the graph with `ninja -t query`, level by level, through phony targets and installed files only (an install edge has
  # the installed files of its dependencies as inputs; compile steps below it are not followed).
  local front=$mods next n seen=" " lvl=0 q
  for n in $front; do seen="$seen$n "; done
  for n in $front; do [[ $n = $rel/* ]] && echo "${n#$rel/}"; done > $OUT/.inputs
  while [ -n "$front" ]; do lvl=$((lvl + 1)); [ $lvl -le 64 ] || { echo "device: install closure deeper than 64 levels"; return 1; }
    q=$(cd $X && prebuilts/build-tools/linux-x86/bin/ninja -f out/combined-${LUNCH%%-*}.ninja -t query $front) || { echo "device: ninja query failed"; return 1; }
    next=
    for n in $(echo "$q" | awk '/^  input:/{i=1;next} /^  [a-z]+:/{i=0} i&&/^    /{sub(/^ +(\|[|@]? )?/,""); print}' | sort -u); do
      case $n in $rel/system/*|$rel/vendor/*|$rel/root/*) ;; */*) continue;; esac
      [[ "$seen" = *" $n "* ]] && continue; seen="$seen$n "; next="$next $n"
      [[ $n = $rel/* ]] && echo "${n#$rel/}" >> $OUT/.inputs
    done
    front=$next
  done
  sort -u -o $OUT/.inputs $OUT/.inputs
  grep -E '^(system|vendor)/' $OUT/.inputs | grep -vE '^(system|vendor)/lib/|/x86/|^(system|vendor|system/system_ext)/apex/' > $OUT/.files \
    || { echo "device: no installed files in the closure of data/device-modules.txt"; return 1; }
  while read -r f; do [ -f $PO/$f ] || [ -L $PO/$f ] || continue;   # symlinks too: /system/bin/linker64, /system/lib64/libc.so point into /apex
    mkdir -p $OUT/${f%/*}; cp -a --reflink=auto $PO/$f $OUT/$f; done < $OUT/.files
  cp $PO/root/init.environ.rc $OUT/init.environ.rc; mkdir -p $OUT/vendor/etc
  # the audio HAL of AHL (aosp/vendor/ahl/hal/audio, AOSP's reference HAL on PipeWire): a host program (glibc role) of this
  # build, with the host libraries of the build it needs, beside it as its RUNPATH ($ORIGIN/../lib64) finds them; likewise
  # the desktop bridge (aosp/vendor/ahl/desktop, ahl.DesktopBridge: the desktop's D-Bus for the broker over RPC binder)
  mkdir -p $OUT/host/bin $OUT/host/lib64; cp $HX/bin/ahl_audio_hal $HX/bin/ahl_desktop_bridge $OUT/host/bin/
  local todo="$OUT/host/bin/ahl_audio_hal $OUT/host/bin/ahl_desktop_bridge" more
  while [ -n "$todo" ]; do more=
    for f in $todo; do for l in $(readelf -d $f | sed -n 's/.*(NEEDED).*\[\(.*\)\]$/\1/p'); do
      [ -f $HX/lib64/$l ] && [ ! -f $OUT/host/lib64/$l ] && { cp $HX/lib64/$l $OUT/host/lib64/; more="$more $OUT/host/lib64/$l"; }; done; done
    todo=$more; done
  # test programs of the smoke parts (aosp/vendor/ahl/tests), not in the world's partitions: test/bin, which the Flatpak leaves out
  # (ahl_rpcbinder: a host program, its libraries those of host/lib64)
  mkdir -p $OUT/test/bin; cp $PO/system/bin/ahl_apptone $PO/system/bin/ahl_mediaplay $HX/bin/ahl_rpcbinder $OUT/test/bin/
  # its init service and VINTF fragment, where the broker reads those of the world's HALs (ahl.Hals)
  mkdir -p $OUT/vendor/etc/init $OUT/vendor/etc/vintf/manifest
  cp $R/data/ahl_audio_hal.rc $R/data/ahl_audio_effect_hal.rc $OUT/vendor/etc/init/; cp $R/data/ahl_audio_hal.xml $R/data/ahl_audio_effect_hal.xml $OUT/vendor/etc/vintf/manifest/
  # the device's additions to the seccomp policies of the media services (minijail reads them after the APEX's own)
  mkdir -p $OUT/vendor/etc/seccomp_policy; cp $R/data/seccomp/*.policy $OUT/vendor/etc/seccomp_policy/
  # the audio policy configuration of a generic device, as its prebuilt_etc modules install it (frameworks/av/services/audiopolicy/
  # config/Android.bp; a Soong namespace of its own that the product does not import): the HAL makes its modules from it
  # (AudioPolicyConfigXmlConverter: none without it), audioserver its policy
  local ap=$X/frameworks/av/services/audiopolicy/config
  cp $ap/audio_policy_configuration_generic.xml $OUT/vendor/etc/audio_policy_configuration.xml
  for f in primary_audio_policy_configuration r_submix_audio_policy_configuration audio_policy_volumes default_volume_tables surround_sound_configuration_5_0; do
    cp $ap/$f.xml $OUT/vendor/etc/; done
  # the effects HAL's configuration, as its prebuilt_etc module installs it (hardware/interfaces/audio/aidl/default/Android.bp
  # audio_effects_config.xml: enabled only by a Soong config variable the product does not set; the APEX has none)
  cp $X/hardware/interfaces/audio/aidl/default/audio_effects_config.xml $OUT/vendor/etc/
  # system/etc/linker.config.pb as the make part of the build writes it for the system image (build/make/core/Makefile,
  # SYSTEM_LINKER_CONFIG), over this world's system: the stub libraries it provides and what it requires from the APEXes
  # (libnativeloader of the ART APEX ...); without it linkerconfig links the default namespace to no APEX
  local mv=$X/out/soong/make_vars-${LUNCH%%-*}.mk clc=$HX/bin/conv_linker_config lc=$OUT/system/etc/linker.config.pb
  $clc proto --force -s $X/system/core/rootdir/etc/linker.config.json -o $lc.step1
  $clc systemprovide --source $lc.step1 --output $lc --value "$(sed -n 's/^SOONG_STUB_LIBRARIES := //p' $mv)" --system $OUT/system
  $clc append --source $lc --output $lc --key requireLibs \
    --value "$(for l in $(sed -n 's/^SOONG_LLNDK_MOVED_TO_APEX_LIBRARIES := //p' $mv); do printf ' %s.so' $l; done)"
  $clc append --source $lc --output $lc --key provideLibs --value "$(for l in $(cat $OUT/.extra_stubs); do printf ' %s.so' $l; done)"
  rm -f $lc.step1 $OUT/.extra_stubs
  # the task profiles of libprocessgroup (/etc/task_profiles.json on a device; /etc of the Flatpak is the runtime's) as the vendor
  # file it reads beside it, each profile without actions: no cgroup of the sandbox is writable (named deviation, probe P6c)
  python3 -I -c 'import json,sys
j = json.load(open(sys.argv[1]))
for p in j.get("Profiles", []): p["Actions"] = []
j["Attributes"] = []
json.dump(j, open(sys.argv[2], "w"), indent=1)' $X/system/core/libprocessgroup/profiles/task_profiles.json $OUT/vendor/etc/task_profiles.json
  ln -s system/product $OUT/product; ln -s system/system_ext $OUT/system_ext   # system-as-root: /product, /system_ext
  # the WebView provider of the tree (component webview, 330 MB, not copied) where the registry links it (apk-starter seed:
  # /system/webview/webview.apk); the tree is at /app/ahl in the Flatpak and in apk-starter's native sandbox
  ln -s /app/ahl/webview $OUT/system/webview
  # APEX packages, unpacked as apexd activates them (flattened, apex-info-list.xml)
  mkdir -p $OUT/apex; local a info n v m
  { echo '<?xml version="1.0" encoding="utf-8"?>'; echo '<apex-info-list>'; } > $OUT/apex/apex-info-list.xml
  # The package files stay where the system image has them (PackageManagerService parses every active one, InstallPackageHelper
  # scanApexPackages); a compressed one also decompressed, as apexd keeps it in /data/apex/decompressed (its active path).
  # Their paths as apexd writes them (/system/apex/..., /vendor/apex/...): the broker sees /system and /vendor as the mount points
  # they are on a device (device-world.sh AHL_PATHS), so their canonical paths lie in the partitions' canonical folders, where
  # PackageManagerService scans the APKs of an APEX (InstallPackageHelper resolveApexToScanPartition).
  mkdir -p $OUT/system/apex/decompressed
  for f in $(grep -E '^(system|vendor|system/system_ext)/apex/[^/]+\.c?apex$' $OUT/.inputs); do   # vendor: com.android.hardware.audio; system_ext: com.android.compos
    mkdir -p $OUT/${f%/*}; cp --reflink=auto $PO/$f $OUT/${f%/*}/
    a=$PO/$f; if [[ $f = *.capex ]]; then a=$OUT/.tmp.apex; $HX/bin/deapexer decompress --input $PO/$f --output $a; fi
    info=$($HX/bin/deapexer info $a); n=$(echo "$info" | python3 -I -c 'import json,sys; print(json.load(sys.stdin)["name"])')
    v=$(echo "$info" | python3 -I -c 'import json,sys; print(json.load(sys.stdin).get("version",0))')
    $HX/bin/deapexer --debugfs_path $HX/bin/debugfs_static --fsckerofs_path $HX/bin/fsck.erofs extract $a $OUT/apex/$n > /dev/null
    rm -rf $OUT/apex/$n/lib   # no 32 bit
    m=/$f; if [[ $f = *.capex ]]; then m=/system/apex/decompressed/$n@$v.decompressed.apex; mv $a $OUT$m; fi
    echo "  <apex-info moduleName=\"$n\" modulePath=\"$m\" preinstalledModulePath=\"/$f\" versionCode=\"$v\" versionName=\"\" isFactory=\"true\" isActive=\"true\" lastUpdateMillis=\"0\" provideSharedApexLibs=\"false\" partition=\"$(echo ${f%/apex/*} | sed 's|.*/||' | tr a-z A-Z)\"/>" >> $OUT/apex/apex-info-list.xml
  done
  echo '</apex-info-list>' >> $OUT/apex/apex-info-list.xml
  # the composer3 service with the Wayland bridge and the vendor libraries it needs that the world does not have
  mkdir -p $OUT/vendor/bin/hw $OUT/vendor/lib64 $OUT/vendor/etc/init $OUT/vendor/etc/vintf/manifest; cp $X/$HWC3 $OUT/vendor/bin/hw/
  cp $X/device/generic/goldfish/hals/hwc3/hwc3.rc $OUT/vendor/etc/init/; cp $X/device/generic/goldfish/hals/hwc3/hwc3.xml $OUT/vendor/etc/vintf/manifest/   # its init service and instance
  local re=$(ls $X/prebuilts/clang/host/linux-x86/clang-*/bin/llvm-readelf | tail -1) q=($OUT/vendor/bin/hw/${HWC3##*/}) seen=" " c
  while [ ${#q[@]} -gt 0 ]; do f=${q[0]}; q=("${q[@]:1}")
    for l in $($re -d $f | sed -n 's/.*NEEDED.*\[\(.*\)\]/\1/p'); do
      [[ "$seen" = *" $l "* ]] && continue; seen="$seen$l "
      # a vendor program links vendor libraries, the LLNDK and bionic only (not the system's variant of a library)
      [ -f $OUT/vendor/lib64/$l ] || grep -qx "$l" $OUT/system/etc/llndk.libraries.txt || [ -f $OUT/apex/com.android.runtime/lib64/bionic/$l ] && continue
      c=$(find $I -path "*/android_vendor_x86_64_shared*/$l" -not -path '*unstripped*' | head -1)
      [ -n "$c" ] || { echo "device: $l (of ${f##*/}) not built"; return 1; }
      cp $c $OUT/vendor/lib64/$l; q+=($OUT/vendor/lib64/$l)
    done
  done
  # the broker's natives for bionic: libahl_d_rt (installed above), libahl_d_zygote with the tree's clang against the NDK sysroot
  local S=$X/out/soong/ndk/sysroot CL=$(ls -d $X/prebuilts/clang/host/linux-x86/clang-r* | sort | tail -1)/bin/clang
  $CL --target=x86_64-linux-android35 --sysroot=$S -O2 -Wall -fPIC '-Dstrndupa(s,n)=strndup(s,n)' -shared -nostdlib -fuse-ld=lld \
    -I$X/libnativehelper/include_jni -Wl,-soname,libahl_d_zygote.so -Wl,--no-undefined -o $OUT/system/lib64/libahl_d_zygote.so \
    $R/broker/jni/zygote.c $R/broker/jni/zygote_device.c $(ls $S/usr/lib/x86_64-linux-android/35/crtbegin_so.o $X/out/soong/.intermediates/bionic/libc/crtbegin_so/android_x86_64/crtbegin_so.o 2>/dev/null | head -1) -L$S/usr/lib/x86_64-linux-android/35 -lc -ldl \
    $(ls $S/usr/lib/x86_64-linux-android/35/crtend_so.o $X/out/soong/.intermediates/bionic/libc/crtend_so/android_x86_64/crtend_so.o 2>/dev/null | head -1)
  # libahl_d_prio with jni/ahlpath.c: /data a mount point to the broker (AHL_PATHS, device-world.sh), and jni/zygote_child_device.c
  # (child zygotes' filesystem sockets, ahl.SystemZygote); libahl_d_owner: owners
  # without rights for the native services with "capabilities CHOWN" (box.sh hal); libahl_d_appzygote: the preload of an
  # app's AOSP zygote in its sandbox (box.sh appzygote)
  local n; for n in prio:prio_device.c,ahlpath.c,zygote_child_device.c wlfocus:wlfocus.c owner:owner_device.c appzygote:appzygote_device.c; do
    $CL --target=x86_64-linux-android35 --sysroot=$S -O2 -Wall -fPIC -shared -nostdlib -fuse-ld=lld -I$X/libnativehelper/include_jni -Wl,-soname,libahl_d_${n%%:*}.so -Wl,--no-undefined \
      -o $OUT/system/lib64/libahl_d_${n%%:*}.so $(printf "$R/broker/jni/%s " $(echo ${n#*:} | tr , ' ')) $(ls $S/usr/lib/x86_64-linux-android/35/crtbegin_so.o $X/out/soong/.intermediates/bionic/libc/crtbegin_so/android_x86_64/crtbegin_so.o 2>/dev/null | head -1) \
      -L$S/usr/lib/x86_64-linux-android/35 -lc -ldl $(ls $S/usr/lib/x86_64-linux-android/35/crtend_so.o $X/out/soong/.intermediates/bionic/libc/crtend_so/android_x86_64/crtend_so.o 2>/dev/null | head -1) || return 1
  done
  # ahl_resolv: the host of the DnsResolver module (netd's part of it), a native service with its init service in the system's
  # rc files, where the broker reads them (ahl.Hals.startNative)
  $CL --target=x86_64-linux-android35 --sysroot=$S -O2 -Wall -fPIE -pie -nostdlib -fuse-ld=lld -Wl,--no-undefined -o $OUT/system/bin/ahl_resolv \
    $R/broker/jni/resolv_device.c $X/out/soong/.intermediates/bionic/libc/crtbegin_dynamic/android_x86_64/crtbegin_dynamic.o -L$S/usr/lib/x86_64-linux-android/35 \
    -lc -ldl -llog -lbinder_ndk $X/out/soong/.intermediates/bionic/libc/crtend_android/android_x86_64/crtend_android.o || return 1
  cp $R/data/ahl_resolv.rc $OUT/system/etc/init/
  # the system's public libraries (data/device-modules.txt; the module has no install rule, no_full_install), then AHL's
  cp $I/system/core/rootdir/public.libraries.android.txt/android_x86_64/public.libraries.txt $OUT/system/etc/public.libraries.txt || return 1
  printf '%s\n' libahl_d_rt.so libahl_d_zygote.so libahl_d_wlfocus.so libandroid_servers.so libalarm_jni.so >> $OUT/system/etc/public.libraries.txt
  mesa_venus $X/external/mesa3d || return 1
  # init's linker configuration for this world, with its real paths in the Flatpak
  mkdir -p $OUT/linkerconfig
  $HX/bin/linkerconfig --root $OUT --treblelize --target $OUT/linkerconfig > $OUT/.linkerconfig.log 2>&1 || { tail -5 $OUT/.linkerconfig.log; return 1; }
  for f in $OUT/linkerconfig/ld.config.txt $OUT/linkerconfig/*/ld.config.txt; do [ -f "$f" ] || continue
    sed -E -i 's#^(namespace\.[^ ]+\.permitted\.paths) *\+?= *(/(system|vendor|apex|product|system_ext|odm)(/.*)?)$#&\n\1 += '$FLATPAK_ROOT'\2#' $f; done
  rm -f $OUT/.inputs; mv $OUT/.files $OUT/files.txt
  du -sh $OUT/system $OUT/vendor $OUT/apex
}
# Vulkan of the world's bionic processes (AHL draft 7.2 §11): Mesa's Venus driver of the tree (external/mesa3d with
# aosp/patches/external-mesa3d-0001), vendor/lib64/hw/vulkan.virtio.so as ro.hardware.vulkan=virtio loads it. Soong builds
# no Venus, so Meson with the tree's clang against the NDK sysroot (as the natives above); android-stub: Mesa's stub
# libraries of libcutils, libhardware, liblog, libnativewindow and libsync for the link, the world's at run time; libdrm the
# world's vendor library (minigbm's). It reaches its render server over vtest (device-world.sh: vendor.mesa.vn.debug,
# vendor.mesa.vtest.socket.name; broker/box.sh hal), Gralloc buffers through minigbm's gralloc0 module (u_gralloc CrOS API).
mesa_venus() {   # SRC: Mesa's source
  local src=$1 B=$BUILD/mesa-venus-$ARCH S=$X/out/soong/ndk/sysroot I=$X/out/soong/.intermediates
  # the tree's default clang (Soong's ClangDefaultVersion) and its NDK libc++, linked statically (Mesa's few C++ files)
  local CLV=$(sed -n 's/^[[:space:]]*ClangDefaultVersion *= *"\(clang-r[0-9a-z]*\)".*/\1/p' $X/build/soong/cc/config/global.go)
  local CLD=$X/prebuilts/clang/host/linux-x86/$CLV/bin CXX=$X/prebuilts/clang/host/linux-x86/$CLV/android_libc++/ndk/x86_64
  mkdir -p $B.crt $B.pc
  # the crt objects of the device build (the NDK sysroot of the tree has none for API 35)
  for f in crtbegin_so crtend_so crtbegin_dynamic crtend_android; do ln -sfn $I/bionic/libc/$f/android_x86_64/$f.o $B.crt/$f.o; done
  local v=$(sed -n "s/^ *version *: *'\(2\.4\.[0-9]*\)'.*/\1/p" $X/external/libdrm/meson.build | head -1)
  printf 'Name: libdrm\nDescription: libdrm of the device world\nVersion: %s\nCflags: -I%s -I%s/include/drm\nLibs: -L%s -ldrm\n' \
    $v $X/external/libdrm $X/external/libdrm $OUT/vendor/lib64 > $B.pc/libdrm.pc
  { echo "[binaries]"
    echo "c = ['$CLD/clang', '--target=x86_64-linux-android35', '--sysroot=$S', '-B$B.crt']"
    echo "cpp = ['$CLD/clang++', '--target=x86_64-linux-android35', '--sysroot=$S', '-B$B.crt']"
    echo "ar = '$CLD/llvm-ar'"; echo "strip = '$CLD/llvm-strip'"; echo "pkg-config = 'pkg-config'"
    echo "[built-in options]"
    echo "cpp_args = ['-nostdinc++', '-isystem', '$CXX/include/c++/v1', '-isystem', '$CLD/../include/c++/v1']"
    echo "cpp_link_args = ['-nostdlib++', '-L$CXX/lib', '-lc++_static', '-lc++abi']"
    echo "[properties]"; echo "pkg_config_libdir = '$B.pc'"
    echo "[host_machine]"; echo "system = 'android'"; echo "cpu_family = 'x86_64'"; echo "cpu = 'x86_64'"; echo "endian = 'little'"; } > $B.cross
  rm -rf $B
  PKG_CONFIG_LIBDIR=$B.pc meson setup $B $src --cross-file $B.cross --buildtype=release -Dplatforms=android -Dandroid-stub=true \
    -Dplatform-sdk-version=35 -Dvulkan-drivers=virtio -Dgallium-drivers= -Dopengl=false -Degl=disabled -Dgles1=disabled -Dgles2=disabled \
    -Dgbm=disabled -Dglx=disabled -Dllvm=disabled -Dshader-cache=disabled -Dzstd=disabled -Dexpat=disabled -Dxmlconfig=disabled \
    -Dvalgrind=disabled -Dlibunwind=disabled -Dandroid-libbacktrace=disabled -Dperfetto=false -Dbuild-tests=false > $LOG.mesa 2>&1 \
    || { tail -20 $LOG.mesa; return 1; }
  nice -n 19 ionice -c3 ninja -C $B -j 4 src/virtio/vulkan/libvulkan_virtio.so >> $LOG.mesa 2>&1 || { tail -20 $LOG.mesa; return 1; }
  mkdir -p $OUT/vendor/lib64/hw; cp $B/src/virtio/vulkan/libvulkan_virtio.so $OUT/vendor/lib64/hw/vulkan.virtio.so
  $CLD/llvm-strip --strip-unneeded $OUT/vendor/lib64/hw/vulkan.virtio.so
}
