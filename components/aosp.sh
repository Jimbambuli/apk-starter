# AOSP outputs: host ART, boot jars incl. unchanged framework.jar/services.jar, host libandroid_runtime (hwui/Skia),
# our Soong loaders (aosp/vendor/weg-c). Tree: $X (repo checkout, android16-qpr2-release), patches aosp/patches/series.
# Arch: host x86_64 only. libandroid_runtime by host path: the module name also builds the device variants.
DEPS=""
LUNCH=aosp_x86_64-bp4a-userdebug
TARGETS="framework framework-res ext services build-art-host out/host/linux-x86/lib64/libandroid_runtime.so libprobe_a3_rt libprobe_d_rt libwegc_gpu libwegc_kcm libwegc_input libwebviewchromium_plat_support_host
 DocumentsUI ExternalStorageProvider PermissionController IntentResolver WegcDocumentsUIOverlay out/host/linux-x86/bin/idmap2
 $(cat $R/data/bootjar-modules.txt) $(cat $R/data/aosp-font-targets.txt)"
keytext() {
  echo "lunch $LUNCH"; echo "targets $TARGETS"
  (cd $X && HOME=$C/home $C/bin/repo manifest -r -o -)   # pinned revision of every project
  hashfiles aosp data/bootjar-modules.txt data/bootjar-paths.txt data/aosp-font-targets.txt
}
# Bring the tree to "HEAD + our series" per project, rewriting only files that differ (keeps mtimes -> no needless rebuild).
# Projects another branch's series patched ($C/aosp-patched-projects, kept on the build machine) go back to HEAD.
apply_series() {
  local p
  { awk '{print $1}' $R/aosp/patches/series; cat $C/aosp-patched-projects 2>/dev/null || true; } | sort -u > $C/.pp.$$
  mv $C/.pp.$$ $C/aosp-patched-projects
  for p in $(awk '{print $1}' $R/aosp/patches/series | sort -u | comm -13 - $C/aosp-patched-projects); do
    if [ -n "$(git -C $X/$p status --porcelain --untracked-files=no)" ]; then echo "patch: reset $p"; git -C $X/$p checkout -- .; fi
  done
  for p in $(awk '{print $1}' $R/aosp/patches/series | sort -u); do
    local idx=$(mktemp) g="git -C $X/$p"
    GIT_INDEX_FILE=$idx $g read-tree HEAD
    GIT_INDEX_FILE=$idx $g apply --cached $(awk -v p=$p -v d=$R/aosp/patches '$1==p {print d "/" $2}' $R/aosp/patches/series)
    local diff=$(GIT_INDEX_FILE=$idx $g diff --name-only)
    [ -n "$diff" ] && { echo "patch: rewrite $p: $diff"; GIT_INDEX_FILE=$idx $g checkout-index -f -- $diff; }
    rm -f $idx
  done
}
build() {
  # the AOSP tree is shared by parallel work (steps 2-4): patches, vendor sync, m and the output copy under one lock
  local TL; exec {TL}>$C/aosp-tree.lock; flock $TL
  apply_series
  # only our own vendor/weg-c subdirs; others' subdirs stay
  local d; for d in $R/aosp/vendor/weg-c/*/; do mkdir -p $X/vendor/weg-c/$(basename $d); rsync -rc --delete $d $X/vendor/weg-c/$(basename $d)/; done
  take_slots 3
  (cd $X && export HOME=$C/home XDG_CACHE_HOME=$C/home/.cache && source build/envsetup.sh >/dev/null && lunch $LUNCH >/dev/null \
    && nice -n 19 ionice -c3 m -j12 $TARGETS) > $LOG.m 2>&1 || { tail -30 $LOG.m | grep -E 'FAILED|error' | head; return 1; }
  release_slots
  local HX=$X/out/host/linux-x86 PO=$X/out/target/product/generic_x86_64 I=$X/out/soong/.intermediates cp="cp -a --reflink=auto"
  mkdir -p $OUT/art/bin $OUT/system/framework/bootjars $OUT/system/etc $OUT/system/icu $OUT/sdk \
    $OUT/system/usr/keylayout $OUT/system/usr/keychars $OUT/system/lib64 $OUT/system/bin
  $cp $HX/lib64 $HX/framework $HX/com.android.i18n $HX/com.android.tzdata $OUT/art/
  $cp $HX/bin/dalvikvm64 $OUT/art/bin/
  $cp $I/frameworks/base/framework-minus-apex/android_common/aligned/framework.jar $PO/system/framework/{framework-res.apk,ext.jar,services.jar} $OUT/system/framework/
  awk '$2 != ""' $R/data/bootjar-paths.txt | while read n p; do $cp $I/${p#./} $OUT/system/framework/bootjars/$n.jar; echo $n; done > $OUT/system/framework/bootjars.txt
  $cp $PO/system/fonts $OUT/system/; $cp $PO/system/etc/{fonts.xml,font_fallback.xml} $OUT/system/etc/
  touch $OUT/system/etc/ld.config.arm64.txt   # bind target for the native bridge bundle
  $cp $PO/system/build.prop $OUT/system/
  # unchanged AOSP system apps (platform-signed with the build's key, as framework-res): file picker (Storage Access
  # Framework: DocumentsUI + ExternalStorageProvider), the permission dialogs, the share and "open with" choosers
  mkdir -p $OUT/system/priv-app
  for a in DocumentsUI ExternalStorageProvider PermissionController IntentResolver; do $cp $PO/system/priv-app/$a/$a.apk $OUT/system/priv-app/; done
  # device configuration of DocumentsUI (static resource overlay, vendor/weg-c/overlay) and the idmap2 that enables it
  mkdir -p $OUT/system/product/overlay; $cp $PO/system/product/overlay/WegcDocumentsUIOverlay.apk $OUT/system/product/overlay/
  $cp $HX/bin/idmap2 $OUT/art/bin/
  # key layouts, character maps and device configurations as on a device (EventHub of the broker: vendor .kl files)
  mkdir -p $OUT/system/usr/idc
  $cp $X/frameworks/base/data/keyboards/*.kl $OUT/system/usr/keylayout/
  $cp $X/frameworks/base/data/keyboards/*.kcm $OUT/system/usr/keychars/
  $cp $X/frameworks/base/data/keyboards/*.idc $OUT/system/usr/idc/
  ln -s ../../system $OUT/art/bin/system   # libinput finds them on the host at <executable dir>/system/usr (no ANDROID_ROOT)
  $cp $(ls $X/external/icu/icu4c/source/stubdata/icudt*l.dat | head -1) $OUT/system/icu/icudt.dat
  # compile-time classes (incl. @hide) and tools for our Java components
  $cp $I/frameworks/base/framework-minus-apex/android_common/combined/framework.jar $OUT/sdk/framework-classes.jar
  $cp $I/frameworks/base/services/services/android_common/combined/services.jar $OUT/sdk/services-classes.jar
  $cp $X/prebuilts/sdk/36/public/android.jar $X/prebuilts/r8/r8.jar $OUT/sdk/
  exec {TL}>&-
}
