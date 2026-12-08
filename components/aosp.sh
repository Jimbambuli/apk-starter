# AOSP outputs for our own Java: the classes it is compiled against (framework and services with their hidden API, the
# public android.jar) and r8. Tree: $X (repo checkout, android16-qpr2-release) with the patches of aosp/patches/series and our
# modules in vendor/ahl (aosp/vendor/ahl); components/device.sh builds the device world in the same tree.
# Product: ahl_x86_64 (aosp/vendor/ahl/product), aosp_x86_64 without the device's 32-bit architecture.
DEPS=""
LUNCH=ahl_x86_64-bp4a-userdebug
PRODUCT_OUT=out/target/product/ahl_x86_64
# javac's class jars of framework-minus-apex and services, by their paths in the intermediates
FRAMEWORK_CLASSES=out/soong/.intermediates/frameworks/base/framework-minus-apex/android_common/combined/framework.jar
SERVICES_CLASSES=out/soong/.intermediates/frameworks/base/services/services/android_common/combined/services.jar
TARGETS="$FRAMEWORK_CLASSES $SERVICES_CLASSES"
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
  hashfiles aosp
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
# $X/vendor/ahl is exactly our aosp/vendor/ahl: a module directory removed here leaves the tree too
sync_vendor() {
  mkdir -p $X/vendor/ahl
  rsync -rlc --delete $R/aosp/vendor/ahl/ $X/vendor/ahl/
}
build() {
  # the AOSP tree is shared by every build of it: patches, vendor sync, m and the output copy under one lock
  [ -n "${TREELOCK:-}" ] || tree_lock   # bau's queue has taken it
  apply_series
  check_no_aosp_sed || return 1
  sync_vendor
  # FORCE_BUILD_LLVM_COMPONENTS: AOSP's switch for the host's LLVM and clang from their sources instead of the SDK's prebuilt ones, which need
  # libncurses.so.5 (not on the build machine, not in the Flatpak runtime); llvm-rs-cc of CtsRenderscriptTestCases runs on them.
  # Every m in this tree sets it (bau --cts too): another value makes Soong analyse everything again.
  # ccache for the C/C++ compiles (Soong's CC_WRAPPER, the settings of build/make/core/ccache.mk): a project that a series
  # change rewrites compiles from the cache when its content was built before. Own cache dir and size (not native's).
  # CC_WRAPPER is part of Soong's analysis: every m in this tree has to set the same value (bau --cts too, aosp_env).
  (cd $X && aosp_env && source build/envsetup.sh >/dev/null && lunch $LUNCH >/dev/null \
    && nice -n 19 ionice -c3 m -j$(nproc) $TARGETS) > $LOG.m 2>&1 || { tail -30 $LOG.m | grep -E 'FAILED|error' | head; return 1; }
  local cp="cp -a --reflink=auto"
  # compile-time classes (incl. @hide) and tools for our Java components
  mkdir -p $OUT/sdk
  $cp $X/$FRAMEWORK_CLASSES $OUT/sdk/framework-classes.jar
  $cp $X/$SERVICES_CLASSES $OUT/sdk/services-classes.jar
  $cp $X/prebuilts/sdk/36/public/android.jar $X/prebuilts/r8/r8.jar $OUT/sdk/
  lock_free $TREELOCK
}
