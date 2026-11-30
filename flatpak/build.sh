#!/bin/bash
# build.sh TREE WORK [BRANCH] : io.github.Jimbambuli.ApkStarter from an assembled tree (real files, e.g. `tar -ch` of a
#   bau tree), installed into the user installation as BRANCH (default master), and a single-file bundle
#   WORK/apk-starter-ARCH.flatpak (not with FP_NO_BUNDLE=1). env FB_OPTS: extra flatpak-builder options (LXC: --disable-rofiles-fuse)
set -e
T=$(readlink -f $1); WK=$(mkdir -p $2 && readlink -f $2); BR=${3:-master}; F=$(cd $(dirname $0) && pwd -P); ID=io.github.Jimbambuli.ApkStarter
for d in art system broker java own webview bionic digitalis data; do [ -d $T/$d ] && [ ! -L $T/$d ] || { echo "tree: $d missing or a symlink"; exit 2; }; done
S=$WK/stage; mkdir -p $S/src
cp $F/$ID.yml $F/$ID.metainfo.xml $S/; cp $F/src/mkroot.sh $F/src/hostlibs.sh $F/src/apk-starter.sh $F/src/wegc-box.sh $F/../broker/jni/wegcuid.c $F/../broker/jni/pidburn.c $S/src/
ln -sfn $T $S/tree
t=$(date +%s)
flatpak-builder --user --force-clean $FB_OPTS --default-branch=$BR --repo=$WK/repo --install --state-dir=$WK/state $WK/build $S/$ID.yml
b=$(date +%s)
[ -n "$FP_NO_BUNDLE" ] && { echo "build $((b-t)) s"; exit 0; }
flatpak build-bundle $WK/repo $WK/apk-starter-$(uname -m).flatpak $ID $BR
e=$(date +%s); echo "build $((b-t)) s, bundle $((e-b)) s, $(stat -c %s $WK/apk-starter-$(uname -m).flatpak) bytes"
