#!/bin/bash
# build.sh TREE WORK [BRANCH] : io.github.Jimbambuli.ApkStarter from a bau tree (its parts may be links into bau's store),
#   installed into the user installation as BRANCH (default master), and a single-file bundle
#   WORK/apk-starter-ARCH.flatpak (not with FP_NO_BUNDLE=1). The tree is copied to WORK/tree with only its own links resolved
#   (each part's directory): the device world inside keeps its absolute links into /system and /apex, which a copy with
#   every link followed (`tar -ch`) loses. env FB_STARTER: the starter app's APK (the manifest's starter/, else the tree's).
#   env FB_OPTS: extra flatpak-builder options (LXC: --disable-rofiles-fuse);
#   FB_STATE, FB_REPO: flatpak-builder's state dir and the OSTree repo outside WORK, kept between builds (only what changed is built, compressed
#   and committed again; default WORK/state and WORK/repo); FB_NO_INSTALL=1: only the repo, not the user installation (the bundle or a pull from the repo delivers it)
set -e
T=$(readlink -f $1); WK=$(mkdir -p $2 && readlink -f $2); BR=${3:-master}; F=$(cd $(dirname $0) && pwd -P); ID=io.github.Jimbambuli.ApkStarter
for d in art system broker java own webview bionic digitalis data device venus; do [ -d $T/$d ] || { echo "tree: $d missing"; exit 2; }; done
C=$WK/tree; [ "$T" != "$C" ] || { echo "tree: not WORK/tree itself"; exit 2; }; rm -rf $C; mkdir -p $C
for e in $T/*; do n=${e##*/}; if [ -d $e ]; then mkdir -p $C/$n && cp -a --reflink=auto $(readlink -f $e)/. $C/$n/; else cp -L $e $C/$n; fi; done
[ -n "$FB_STARTER" ] && mkdir -p $C/starter && cp $FB_STARTER $C/starter/apk-starter.apk
INST=--install; [ -n "$FB_NO_INSTALL" ] && INST=
S=$WK/stage; mkdir -p $S/src; ST=${FB_STATE:-$WK/state}; RP=${FB_REPO:-$WK/repo}; mkdir -p $ST
cp $F/$ID.yml $F/$ID.metainfo.xml $F/$ID.desktop $F/$ID.svg $S/; cp $F/src/mkroot.sh $F/src/hostlibs.sh $F/src/apk-starter.sh $F/src/ahl-box.sh $S/src/
ln -sfn $C $S/tree
# flatpak-builder from the distribution, else Flathub's org.flatpak.Builder (flatpak install --user flathub org.flatpak.Builder; no package needed)
# the Builder app has a user installation of its own (its XDG_DATA_HOME): it is pointed to the user's, where the Sdk and the Platform are
FPB=(flatpak-builder); command -v flatpak-builder > /dev/null || FPB=(flatpak run --env=FLATPAK_USER_DIR=${XDG_DATA_HOME:-$HOME/.local/share}/flatpak org.flatpak.Builder)
t=$(date +%s)
"${FPB[@]}" --user --force-clean $FB_OPTS --default-branch=$BR --repo=$RP $INST --state-dir=$ST $WK/build $S/$ID.yml
b=$(date +%s)
[ -n "$FP_NO_BUNDLE" ] && { echo "build $((b-t)) s"; exit 0; }
flatpak build-bundle $RP $WK/apk-starter-$(uname -m).flatpak $ID $BR
e=$(date +%s); echo "build $((b-t)) s, bundle $((e-b)) s, $(stat -c %s $WK/apk-starter-$(uname -m).flatpak) bytes"
