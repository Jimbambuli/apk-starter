# AOSP outputs: host ART, boot jars incl. unchanged framework.jar/services.jar, host libandroid_runtime (hwui/Skia),
# our Soong loaders (aosp/vendor/ahl). Tree: $X (repo checkout, android16-qpr2-release), patches aosp/patches/series.
# Arch: host x86_64 only. libandroid_runtime by host path: the module name also builds the device variants.
# Product: ahl_x86_64 (aosp/vendor/ahl/product), aosp_x86_64 without the device's 32-bit architecture.
DEPS=""
LUNCH=ahl_x86_64-bp4a-userdebug
PRODUCT_OUT=out/target/product/ahl_x86_64
# AOSP's software audio effects, loaded by the effects factory of libaudioeffect_jni from /vendor/lib64/soundfx
SOUNDFX="libbundlewrapper libreverbwrapper libvisualizer libdownmix libldnhncr libdynproc libaudiopreprocessing"
EXTRACTORS="libaacextractor libamrextractor libflacextractor libmidiextractor libmkvextractor libmp3extractor libmp4extractor libmpeg2extractor liboggextractor libwavextractor"
# shared libraries (uses-library): those of base_system.mk, media_system.mk and generic_system.mk
SDKLIBS="org.apache.http.legacy com.android.location.provider com.android.future.usb.accessory javax.obex com.android.nfc_extras com.android.media.remotedisplay com.android.mediadrm.signer"
TESTLIBS="android.test.base android.test.mock android.test.runner"   # their entries: platform.xml
# The Android world's native processes (broker/src/ahl/Hals.java, box.sh hal): unchanged programs of the x86_64 device build
# (bionic), with their rc and VINTF manifest files; ahl_property_area makes their property area (aosp/vendor/ahl/hal)
DEVICE="vendor/bin/hw/android.hardware.lights-service.example vendor/etc/init/lights-default.rc vendor/etc/vintf/manifest/lights-default.xml system/bin/ahl_property_area"
DEVICE_MODULES="android.hardware.lights-service.example ahl_property_area linker"
# AHL's HALs at Android's HAL boundary for the device-ART path (AHL draft 7.1 §3, §9, §11): the composer3 reference service with
# the Wayland bridge's frame composer (device-generic-goldfish-0001; goldfish is a namespace the product does not export, so by its
# intermediates path) and the InputReader's event source (frameworks-native-0013)
HWC3=out/soong/.intermediates/device/generic/goldfish/hals/hwc3/android.hardware.graphics.composer3-service.ranchu/android_vendor_x86_64/android.hardware.graphics.composer3-service.ranchu
BRIDGE_MODULES="$HWC3 libahl_eventhub"
# the properties files: a device build has them from its image targets, this tree only builds what TARGETS names (BAU5: first cold build missed them)
PROP_FILES="$PRODUCT_OUT/system/build.prop $PRODUCT_OUT/vendor/build.prop"
TARGETS="framework framework-res ext $(printf '%s.impl ' $SDKLIBS $TESTLIBS) $(printf '%s.xml ' $SDKLIBS) services build-art-host out/host/linux-x86/lib64/libandroid_runtime.so libahl_a3_rt libahl_d_rt libahl_stagefright libahl_audioeffect_jni libahl_visualizer libahl_ldnhncr libahl_dynproc $(for l in $SOUNDFX; do echo out/host/linux-x86/lib64/soundfx/$l.so; done) libahl_shaper libahl_amidi libahl_pdfclient libahl_FFTEm libahl_dng libahl_idmap2 libahl_connectivity_jni libahl_connectivity_tiramisu_jni service-connectivity stable_cronet_components_cronet_android_cronet ServiceConnectivityResources libahl_rs_jni libahl_RS_internal libahl_RSDriver libahl_RSCacheDir ahl_bcc ahl_ld.mc out/host/linux-x86/lib64/libcompiler_rt.so out/host/linux-x86/lib64/libneuralnetworks.so $(for l in $EXTRACTORS; do echo out/host/linux-x86/lib64/extractors/$l.so; done) libahl_gpu libahl_gui libahl_kcm libahl_input libwebviewchromium_plat_support_host libahl_cas out/host/linux-x86/lib64/mediacas/libclearkeycasplugin.so $DEVICE_MODULES $BRIDGE_MODULES $PROP_FILES
 DocumentsUI ExternalStorageProvider PermissionController IntentResolver TelephonyProvider CarrierConfig Shell MediaProvider DownloadProvider ContactsProvider CalendarProvider Contacts Calendar CredentialManager CompanionDeviceManager Telecom BlockedNumberProvider AhlDocumentsUIOverlay AhlRingtonePlayer CameraExtensionsProxy WindowManager-Shell out/soong/.intermediates/vendor/ahl/wmshell/AhlWMShellRes/android_common/package-res.apk out/soong/.intermediates/vendor/ahl/wmshell/AhlWMShellRes/android_common/busybox/R.jar out/host/linux-x86/bin/idmap2 out/soong/compat_config/merged_compat_config.xml
 $(cat $R/data/bootjar-modules.txt) $(cat $R/data/aosp-font-targets.txt)"
# the environment of every m in the tree (FORCE_BUILD_LLVM_COMPONENTS: see build; CC_WRAPPER: ccache, if the machine has it)
aosp_env() {
  export HOME=$C/home XDG_CACHE_HOME=$C/home/.cache FORCE_BUILD_LLVM_COMPONENTS=true
  export CC_WRAPPER=$(command -v ccache || true) CCACHE_DIR=${AHL_AOSP_CCACHE:-$C/ccache-aosp} CCACHE_MAXSIZE=${AHL_AOSP_CCACHE_SIZE:-80G}
  # compiler check by content (clang is 3.6 MB, the rest in libclang-cpp): the cache serves other trees of the same sources too
  export CCACHE_COMPILERCHECK=content CCACHE_SLOPPINESS=time_macros,include_file_mtime,file_macro CCACHE_BASEDIR=/
}
keytext() {
  echo "lunch $LUNCH"; echo "targets $TARGETS"
  (cd $X && HOME=$C/home $C/bin/repo manifest -r -o -)   # pinned revision of every project
  (cd $R && find aosp -type l -printf "%p %l\n" | LC_ALL=C sort)
  hashfiles aosp data/audio_effects.xml data/media_profiles.xml data/bootjar-modules.txt data/bootjar-paths.txt data/aosp-font-targets.txt data/boot-image-classes.txt
}
# Bring the tree to "HEAD + our series" per project, rewriting only files that differ (keeps mtimes -> no needless rebuild).
# Projects another branch's series patched ($X-patched-projects, kept on the build machine) go back to HEAD.
apply_series() {
  local p
  { awk '{print $1}' $R/aosp/patches/series; cat $X-patched-projects 2>/dev/null || true; } | sort -u > $X-patched-projects.$$
  mv $X-patched-projects.$$ $X-patched-projects
  for p in $(awk '{print $1}' $R/aosp/patches/series | sort -u | comm -13 - $X-patched-projects); do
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
# Build check: no genrule of ours edits AOSP sources at build time (sed/awk/perl over them). Changes to AOSP sources are patches
# (aosp/patches), hooks live in aosp/vendor/ahl. Looks at our vendor Android.bp files and at the Android.bp lines our series added.
check_no_aosp_sed() {
  local bad p out re='(^|[^[:alnum:]_.-])(sed|awk|perl)([^[:alnum:]_-]|$)'
  bad=$(grep -rnE "$re" --include=Android.bp $R/aosp/vendor/ahl || true)$'\n'
  for p in $(awk '{print $1}' $R/aosp/patches/series | sort -u); do
    out=$(git -C $X/$p diff -U0 HEAD -- '*.bp' | grep -E "^\+[^+].*$re" | sed "s|^|$p: |" || true)
    bad+="$out"$'\n'
  done
  [ -z "${bad//$'\n'/}" ] || { echo "check_no_aosp_sed: a genrule edits AOSP sources at build time; make it a patch or a hook in aosp/vendor/ahl:"; echo "$bad" | head -20; return 1; }
}
build() {
  # the AOSP tree is shared by parallel work (steps 2-4): patches, vendor sync, m and the output copy under one lock
  tree_lock
  apply_series
  check_no_aosp_sed || return 1
  # only our own vendor/ahl subdirs; others' subdirs stay
  local d; for d in $R/aosp/vendor/ahl/*/; do mkdir -p $X/vendor/ahl/$(basename $d); rsync -rlc --delete $d $X/vendor/ahl/$(basename $d)/; done
  take_slots ${AHL_AOSP_SLOTS:-3}   # fewer when other work shares the machine (not in the key: same output)
  # FORCE_BUILD_LLVM_COMPONENTS: AOSP's switch for the host's LLVM and clang from their sources instead of the SDK's prebuilt ones, which need
  # libncurses.so.5 (not on the build machine, not in the Flatpak runtime); llvm-rs-cc of CtsRenderscriptTestCases runs on them.
  # Every m in this tree sets it (bau --cts too): another value makes Soong analyse everything again.
  # ccache for the C/C++ compiles (Soong's CC_WRAPPER, the settings of build/make/core/ccache.mk): a project that a series
  # change rewrites compiles from the cache when its content was built before. Own cache dir and size (not native's).
  # CC_WRAPPER is part of Soong's analysis: every m in this tree has to set the same value (bau --cts too, aosp_env).
  (cd $X && aosp_env && source build/envsetup.sh >/dev/null && lunch $LUNCH >/dev/null \
    && nice -n 19 ionice -c3 m -j$((4 * ${#HELD[@]})) $TARGETS) > $LOG.m 2>&1 || { tail -30 $LOG.m | grep -E 'FAILED|error' | head; return 1; }
  release_slots
  local HX=$X/out/host/linux-x86 PO=$X/$PRODUCT_OUT I=$X/out/soong/.intermediates cp="cp -a --reflink=auto"
  mkdir -p $OUT/art/bin $OUT/system/framework/bootjars $OUT/system/etc $OUT/system/icu $OUT/sdk \
    $OUT/system/usr/keylayout $OUT/system/usr/keychars $OUT/system/lib64 $OUT/system/bin $OUT/system/webview   # bind targets: lib64, bin, webview
  # of the host output only what the processes use: the programs, the libraries they and we load by name, and those these need
  mkdir -p $OUT/art/{lib64,framework}
  $cp $HX/com.android.i18n $HX/com.android.tzdata $OUT/art/
  $cp $HX/framework/{core-oj,core-libart,core-icu4j,okhttp,bouncycastle,apache-xml,conscrypt}-hostdex.jar $OUT/art/framework/
  $cp $HX/bin/{dalvikvm64,dex2oat64,idmap2} $OUT/art/bin/
  # RenderScript: scripts' bitcode is compiled (bcc) and linked (ld.mc) at run time against the runtime library (frameworks-rs-0001)
  $cp $HX/bin/ahl-bcc $OUT/art/bin/bcc; $cp $HX/bin/ahl-ld.mc $OUT/art/bin/ld.mc
  local want="libart.so libjavacore.so libopenjdk.so libopenjdkjvm.so libopenjdkjvmti.so libjdwp.so libdt_socket.so libnpt.so libicu_jni.so libjavacrypto.so libandroidio.so
    libnativebridge.so libandroid_runtime.so libahl_a3_rt.so libahl_d_rt.so libahl_gpu.so libgui.so libahl_stagefright.so libaudioeffect_jni.so libahl_shaper.so libahl_amidi.so libpdfclient.so libFFTEm.so libahl_dng.so libidmap2.so libframework-connectivity-jni.so libframework-connectivity-tiramisu-jni.so librs_jni.so libRS_internal.so libRSDriver.so libRSCacheDir.so libcompiler_rt.so libneuralnetworks.so libahl_gl.so libahl_kcm.so libahl_input.so libwebviewchromium_plat_support.so libahl_cas.so" l
  # media extractors: loaded with the first file that is opened (MediaExtractorFactory)
  mkdir -p $OUT/art/lib64/extractors; for l in $EXTRACTORS; do $cp -L $HX/lib64/extractors/$l.so $OUT/art/lib64/extractors/; done
  # audio effects as on a device without a vendor partition: /vendor is /system/vendor (box.sh)
  mkdir -p $OUT/system/vendor/lib64/soundfx $OUT/system/vendor/etc; for l in $SOUNDFX; do $cp -L $HX/lib64/soundfx/$l.so $OUT/system/vendor/lib64/soundfx/; done
  $cp $R/data/audio_effects.xml $OUT/system/vendor/etc/
  # the ClearKey CAS plugin of base_vendor.mk, where the CAS HAL looks for plugins
  mkdir -p $OUT/system/vendor/lib64/mediacas; $cp -L $HX/lib64/mediacas/libclearkeycasplugin.so $OUT/system/vendor/lib64/mediacas/
  for l in $OUT/art/bin/* $OUT/art/lib64/extractors/* $OUT/system/vendor/lib64/soundfx/* $OUT/system/vendor/lib64/mediacas/*; do want="$want $(readelf -d $l | sed -n 's/.*(NEEDED).*\[\(.*\)\]/\1/p')"; done
  set -- $want
  while [ $# -gt 0 ]; do
    if [ -f $HX/lib64/$1 ] && [ ! -e $OUT/art/lib64/$1 ]; then
      $cp -L $HX/lib64/$1 $OUT/art/lib64/
      set -- "$@" $(readelf -d $HX/lib64/$1 | sed -n 's/.*(NEEDED).*\[\(.*\)\]/\1/p')
    fi
    shift
  done
  $cp $X/frameworks/rs/driver/runtime/prebuilts/x86/lib64/libclcore*.bc $OUT/art/lib64/
  chmod u+w $OUT/art/bin/* $OUT/art/lib64/* $OUT/system/vendor/lib64/soundfx/* $OUT/system/vendor/lib64/mediacas/*; strip --strip-unneeded $OUT/art/bin/* $OUT/art/lib64/*.so $OUT/art/lib64/extractors/* $OUT/system/vendor/lib64/soundfx/* $OUT/system/vendor/lib64/mediacas/*
  # the boot image is made on the user's computer (box.sh bootimage) from this profile: our classes, Android's methods
  local prof=$(mktemp -d) j args=()
  { cat $X/art/build/boot/boot-image-profile.txt $X/frameworks/base/boot/boot-image-profile.txt | grep -v '^L'; cat $R/data/boot-image-classes.txt; } > $prof/all.txt
  $cp $I/frameworks/base/framework-minus-apex/android_common/aligned/framework.jar $PO/system/framework/{framework-res.apk,ext.jar,services.jar} $OUT/system/framework/
  awk '$2 != ""' $R/data/bootjar-paths.txt | while read n p; do $cp $I/${p#./} $OUT/system/framework/bootjars/$n.jar; echo $n; done > $OUT/system/framework/bootjars.txt
  for j in $(ls $OUT/art/framework/{core-oj,core-libart,core-icu4j,okhttp,bouncycastle,apache-xml,conscrypt}-hostdex.jar) $OUT/system/framework/{framework,ext}.jar \
      $(sed "s|.*|$OUT/system/framework/bootjars/&.jar|" $OUT/system/framework/bootjars.txt); do args+=(--apk=$j --dex-location=$(basename $j)); done
  $HX/bin/profman --output-profile-type=boot --create-profile-from=$prof/all.txt "${args[@]}" --reference-profile-file=$OUT/art/boot.prof 2> $prof/log
  grep -c 'Could not find\|Failed to find' $prof/log || true   # of lines for classes and methods this build does not have
  test -s $OUT/art/boot.prof
  weg $prof
  echo ${KEY[aosp]} > $OUT/art/key
  $cp $PO/system/fonts $OUT/system/; $cp $PO/system/etc/{fonts.xml,font_fallback.xml} $OUT/system/etc/
  touch $OUT/system/etc/ld.config.arm64.txt   # bind target for the native bridge bundle
  # of platform.xml the shared libraries and the system's power save allowlist (AlarmManagerService's exemption from the exact alarm permission)
  mkdir -p $OUT/system/etc/permissions; { echo "<permissions>"; sed -n -e '/<library/,/\/>/p' -e '/<allow-in-power-save/p' $X/frameworks/base/data/etc/platform.xml; echo "</permissions>"; } > $OUT/system/etc/permissions/platform.xml
  grep -q '<allow-in-power-save package="com.android.providers.calendar"' $OUT/system/etc/permissions/platform.xml
  # NsdService (ahl.Nsd) as the Tethering APEX has it: its code, and its resources app (ahl.Pm: an app of the APEX)
  $cp $I/packages/modules/Connectivity/service/service-connectivity/android_common_apex31/dex/service-connectivity.jar $OUT/system/framework/
  mkdir -p $OUT/system/apex/com.android.tethering/priv-app/ServiceConnectivityResources
  $cp $I/packages/modules/Connectivity/service/ServiceConnectivityResources/ServiceConnectivityResources/android_common_apex31/ServiceConnectivityResources.apk $OUT/system/apex/com.android.tethering/priv-app/ServiceConnectivityResources/
  # HttpEngine: Cronet as the Tethering APEX has it (CronetInTetheringApexDefaults: its jni_libs), the same build for Android
  # (bionic); framework-connectivity-t loads it by name, the app's native bridge links it (broker/box.sh)
  mkdir -p $OUT/system/apex/com.android.tethering/lib64
  local CR=$I/external/cronet/stable
  $cp $CR/components/cronet/android/stable_cronet_components_cronet_android_cronet/android_x86_64_shared_apex31/libmainlinecronet.*.so \
    $CR/third_party/boringssl/stable_cronet_lib{crypto,ssl,pki}/android_x86_64_shared_apex31/stable_cronet_lib*.so $OUT/system/apex/com.android.tethering/lib64/
  for l in $SDKLIBS $TESTLIBS; do $cp $(find $I/external/apache-http $I/frameworks/base -path "*/$l.impl/android_common/dex/$l.jar") $OUT/system/framework/; done
  for l in $SDKLIBS; do $cp $(find $I/external/apache-http $I/frameworks/base -path "*/$l.xml/android_common/$l.xml") $OUT/system/etc/permissions/; done
  $cp $PO/system/build.prop $OUT/system/
  python3 -I $R/aosp/vendor/ahl/media/codecs_xml.py $X/frameworks/av/media/libstagefright/data/media_codecs_sw.xml > $OUT/system/etc/media_codecs.xml
  $cp $R/data/media_profiles.xml $OUT/system/etc/
  mkdir -p $OUT/system/usr/share/bmd; $cp $X/external/neven/Embedded/common/data/APIEm/Modules/RFFstd_501.bmd $OUT/system/usr/share/bmd/   # FaceDetector (libFFTEm) as AOSP's prebuilt_usr_share
  # the compat changes of all modules, as PlatformCompat reads them from system/etc/compatconfig (ahl.Services.Compat)
  mkdir -p $OUT/system/etc/compatconfig; $cp $X/out/soong/compat_config/merged_compat_config.xml $OUT/system/etc/compatconfig/
  # unchanged AOSP system apps (platform-signed with the build's key, as framework-res): file picker (Storage Access
  # Framework: DocumentsUI + ExternalStorageProvider), the permission dialogs, the share and "open with" choosers, the SMS database, the shell's package (com.android.shell: android.uid.shell, uid 2000; its components are not started by anything here)
  mkdir -p $OUT/system/priv-app
  for a in DocumentsUI ExternalStorageProvider PermissionController IntentResolver TelephonyProvider Shell; do $cp $PO/system/priv-app/$a/$a.apk $OUT/system/priv-app/; done
  # MediaStore: AOSP's MediaProvider (the APK of the com.android.mediaprovider APEX, signed with the build's media key) and
  # its privapp allowlist as the APEX has it
  $cp $I/packages/providers/MediaProvider/MediaProvider/android_common/MediaProvider.apk $OUT/system/priv-app/
  $cp $X/packages/providers/MediaProvider/apex/permissions/com.android.providers.media.module.xml $OUT/system/etc/permissions/privapp-permissions-com.android.providers.media.module.xml
  # DownloadManager: AOSP's DownloadProvider (authority downloads, the DocumentsUI root "Downloads": DownloadStorageProvider;
  # signed with the build's media key) and its entry of the platform's privapp allowlist
  $cp $PO/system/priv-app/DownloadProvider/DownloadProvider.apk $OUT/system/priv-app/
  { echo "<permissions>"; sed -n '/<privapp-permissions package="com.android.providers.downloads">/,/<\/privapp-permissions>/p' $X/frameworks/base/data/etc/privapp-permissions-platform.xml; echo "</permissions>"; } \
    > $OUT/system/etc/permissions/privapp-permissions-com.android.providers.downloads.xml
  # the carrier configurations by carrier (CarrierConfigLoader binds its CarrierService): AOSP's default carrier config app
  $cp $PO/system/system_ext/priv-app/CarrierConfig/CarrierConfig.apk $OUT/system/priv-app/
  $cp $X/frameworks/base/data/etc/com.android.carrierconfig.xml $OUT/system/etc/permissions/privapp-permissions-com.android.carrierconfig.xml
  grep -q WRITE_MEDIA_STORAGE $OUT/system/etc/permissions/privapp-permissions-com.android.providers.downloads.xml
  # contacts and call log (ContactsProvider, android.uid.shared, the build's shared key) and calendar (CalendarProvider,
  # android.uid.calendar) as base_system.mk/handheld_system.mk have them, with their entries of the platform's privapp
  # allowlist; the apps that answer INSERT/EDIT/PICK for contacts and events, as handheld_product.mk: Contacts (privileged,
  # shared key, its own allowlist file) and Calendar
  local p; for p in ContactsProvider CalendarProvider; do $cp $PO/system/priv-app/$p/$p.apk $OUT/system/priv-app/; done
  for p in contacts calendar; do
    { echo "<permissions>"; sed -n "/<privapp-permissions package=\"com.android.providers.$p\">/,/<\/privapp-permissions>/p" $X/frameworks/base/data/etc/privapp-permissions-platform.xml; echo "</permissions>"; } \
      > $OUT/system/etc/permissions/privapp-permissions-com.android.providers.$p.xml
    grep -q GET_ACCOUNTS_PRIVILEGED $OUT/system/etc/permissions/privapp-permissions-com.android.providers.$p.xml
  done
  # Telecom (packages/services/Telecomm: TelecomService in the system process, android.uid.system, platform key) with
  # its entry of the platform's privapp allowlist, and the blocked numbers it checks (BlockedNumberProvider,
  # android.uid.shared as ContactsProvider), as base_system.mk has them
  $cp $PO/system/priv-app/Telecom/Telecom.apk $PO/system/priv-app/BlockedNumberProvider/BlockedNumberProvider.apk $OUT/system/priv-app/
  { echo "<permissions>"; sed -n '/<privapp-permissions package="com.android.server.telecom">/,/<\/privapp-permissions>/p' $X/frameworks/base/data/etc/privapp-permissions-platform.xml; echo "</permissions>"; } \
    > $OUT/system/etc/permissions/privapp-permissions-com.android.server.telecom.xml
  grep -q MODIFY_AUDIO_ROUTING $OUT/system/etc/permissions/privapp-permissions-com.android.server.telecom.xml
  $cp $PO/system/product/priv-app/Contacts/Contacts.apk $OUT/system/priv-app/; $cp $X/frameworks/base/data/etc/com.android.contacts.xml $OUT/system/etc/permissions/privapp-permissions-com.android.contacts.xml
  mkdir -p $OUT/system/app; $cp $PO/system/product/app/Calendar/Calendar.apk $OUT/system/app/
  # the companion device dialogs (CompanionDeviceManagerService: config_companionDeviceManagerPackage), platform-signed as
  # base_system.mk has it
  $cp $PO/system/app/CompanionDeviceManager/CompanionDeviceManager.apk $OUT/system/app/
  # the camera extensions' proxy as handheld_system.mk has it; without a vendor's extensions (androidx.camera.extensions.impl,
  # ro.camerax.extensions.enabled) apps never bind it and see no extensions, as on such a device
  $cp $PO/system/app/CameraExtensionsProxy/CameraExtensionsProxy.apk $OUT/system/app/
  # Credential Manager's selector (CredentialManagerUi: config_credentialManagerDialogComponent), privileged and
  # platform-signed as handheld_system.mk has it, with its entry of the platform's privapp allowlist
  $cp $PO/system/priv-app/CredentialManager/CredentialManager.apk $OUT/system/priv-app/
  { echo "<permissions>"; sed -n '/<privapp-permissions package="com.android.credentialmanager">/,/<\/privapp-permissions>/p' $X/frameworks/base/data/etc/privapp-permissions-platform.xml; echo "</permissions>"; } \
    > $OUT/system/etc/permissions/privapp-permissions-com.android.credentialmanager.xml
  grep -q SET_BIOMETRIC_DIALOG_ADVANCED $OUT/system/etc/permissions/privapp-permissions-com.android.credentialmanager.xml
  # the system's ringtone player (SystemUI's RingtonePlayer in an app of its own, aosp/vendor/ahl/ringtone)
  $cp $PO/system/priv-app/AhlRingtonePlayer/AhlRingtonePlayer.apk $OUT/system/priv-app/
  # device configuration of DocumentsUI (static resource overlay, vendor/ahl/overlay) and the idmap2 that enables it
  mkdir -p $OUT/system/product/overlay; $cp $PO/system/product/overlay/AhlDocumentsUIOverlay.apk $OUT/system/product/overlay/
  # key layouts, character maps and device configurations as on a device (EventHub of the broker: vendor .kl files)
  mkdir -p $OUT/system/usr/idc
  $cp $X/frameworks/base/data/keyboards/*.kl $OUT/system/usr/keylayout/
  $cp $X/frameworks/base/data/keyboards/*.kcm $OUT/system/usr/keychars/
  $cp $X/frameworks/base/data/keyboards/*.idc $OUT/system/usr/idc/
  ln -s ../../system $OUT/art/bin/system   # libinput finds them on the host at <executable dir>/system/usr (no ANDROID_ROOT); in box.sh's sandbox /apex/system
  $cp $(ls $X/external/icu/icu4c/source/stubdata/icudt*l.dat | head -1) $OUT/system/icu/icudt.dat
  # compile-time classes (incl. @hide) and tools for our Java components
  $cp $I/frameworks/base/framework-minus-apex/android_common/combined/framework.jar $OUT/sdk/framework-classes.jar
  $cp $I/frameworks/base/services/services/android_common/combined/services.jar $OUT/sdk/services-classes.jar
  $cp $X/prebuilts/sdk/36/public/android.jar $X/prebuilts/r8/r8.jar $OUT/sdk/
  # the app header of WMShell (W2): its resources and the classes of its views as built, with what they need at run time
  local WS=$I/frameworks/base/libs/WindowManager/Shell/WindowManager-Shell/android_common AX=$X/prebuilts/sdk/current/androidx/m2repository/androidx/core; mkdir -p $OUT/sdk/wmshell
  local WR=$I/vendor/ahl/wmshell/AhlWMShellRes/android_common   # linked with final ids like SystemUI (aosp/vendor/ahl/wmshell)
  $cp $WR/package-res.apk $OUT/sdk/wmshell/res.apk; $cp $WR/busybox/R.jar $OUT/sdk/wmshell/R.jar; $cp $WS/kotlin/WindowManager-Shell.jar $OUT/sdk/wmshell/kotlin.jar; $cp $WS/javac/WindowManager-Shell.jar $OUT/sdk/wmshell/javac.jar
  $cp $X/external/kotlinc/lib/kotlin-stdlib.jar $OUT/sdk/wmshell/
  unzip -q -p $(ls $AX/core/*/core-*.aar | tail -1) classes.jar > $OUT/sdk/wmshell/androidx-core.jar; unzip -q -p $(ls $AX/core-ktx/*/core-ktx-*.aar | tail -1) classes.jar > $OUT/sdk/wmshell/androidx-core-ktx.jar
  device_world $PO $OUT/system/device $DEVICE
  lock_free $TREELOCK
}
# device_world PRODUCT_DIR DIR FILE...: the device build's FILEs (paths below PRODUCT_DIR) and the libraries their programs
# need (NEEDED, transitively) into DIR/{system,vendor}, in the layout the bionic linker's default paths expect (no
# ld.config.txt: /system/lib64, /vendor/lib64); bionic of the runtime APEX as its bootstrap copies (there is no APEX here).
# The product directory is shared by every build of this tree (other branches build other modules into it and nothing removes
# them), so a library is taken from vendor/lib64 only if this build's FILEs install it there (their install dependencies in the
# ninja graph); any other vendor/lib64 file is a leftover of another build and the library comes from system/lib64.
device_world() {
  local po=$1 d=$2 f l s t q=() seen=" " re=$(ls $X/prebuilts/clang/host/linux-x86/clang-*/bin/llvm-readelf | tail -1); shift 2
  local rel=${po#$X/} vl
  vl=$(cd $X && prebuilts/build-tools/linux-x86/bin/ninja -f out/combined-${LUNCH%%-*}.ninja -t query $(for f in "$@"; do echo $rel/$f; done)) || { echo "device_world: ninja query failed"; return 1; }
  vl=$'\n'$(echo "$vl" | sed -n "s|.* $rel/vendor/lib64/||p" | sort -u)$'\n'
  mkdir -p $d/system/bin $d/system/lib64 $d/vendor/lib64
  cp $po/system/bin/bootstrap/linker64 $d/system/bin/linker64
  mkdir -p $d/system/bin/bootstrap; ln -s ../linker64 $d/system/bin/bootstrap/linker64   # the interpreter of bootstrap programs
  for f in system/build.prop vendor/build.prop; do [ -f $po/$f ] && cp $po/$f $d/$f; done
  for f in "$@"; do mkdir -p $d/${f%/*}; cp -L $po/$f $d/$f; case $f in */bin/*) q+=($d/$f);; esac; done
  while [ ${#q[@]} -gt 0 ]; do f=${q[0]}; q=("${q[@]:1}")
    for l in $($re -d $f | sed -n 's/.*NEEDED.*\[\(.*\)\]/\1/p'); do
      [[ "$seen" = *" $l "* ]] && continue; seen="$seen$l "
      if [ -f $po/vendor/lib64/$l ] && [[ "$vl" = *$'\n'$l$'\n'* ]]; then t=vendor/lib64 s=$po/vendor/lib64/$l
      elif [ -f $po/system/lib64/bootstrap/$l ]; then t=system/lib64 s=$po/system/lib64/bootstrap/$l
      elif [ -f $po/system/lib64/$l ] && [ ! -L $po/system/lib64/$l ]; then t=system/lib64 s=$po/system/lib64/$l
      else echo "device_world: $l (of $f) not built"; return 1; fi
      cp $s $d/$t/$l; q+=($d/$t/$l)
    done
  done
}
