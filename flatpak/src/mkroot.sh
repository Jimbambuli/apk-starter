# mkroot.sh W : W/root/system, the /system of every process (symlinked from the sandbox root): W/system with Digitalis'
#   fixed paths over it as box.sh binds them (lib64, bin, etc/ld.config.arm64.txt). Digitalis' parts are real copies (ostree
#   stores identical files once): the guest linker refuses a symlinked ld.config (ELOOP). W/root/apex: AOSP's CA store.
W=$1; S=$W/system D=$W/digitalis/system; R=$W/root/system
mkdir -p $R/etc $W/root/apex/com.android.conscrypt
for e in $S/*; do n=${e##*/}; case $n in etc|webview) ;; lib64|bin) [ -d $D ] || ln -s $e $R/$n;; *) ln -s $e $R/$n;; esac; done
for e in $S/etc/*; do ln -s $e $R/etc/; done
if [ -d $D ]; then cp -a $D/lib64 $D/bin $R/; rm -f $R/etc/ld.config.arm64.txt; cp $D/etc/ld.config.arm64.txt $R/etc/; fi
ln -s $W/webview $R/webview
ln -s $W/broker/cacerts $W/root/apex/com.android.conscrypt/cacerts
ln -s $W/art $W/root/apex/com.android.art   # ART at its path in every installation (box.sh A)
ln -s $W/system/apex/com.android.tethering $W/root/apex/com.android.tethering   # the apps of the APEX (box.sh, broker)
# the stage is made with links followed (build.sh): the link of components/aosp.sh again, not a second system directory
[ -L $W/art/bin/system ] || { rm -r $W/art/bin/system; ln -s ../../system $W/art/bin/system; }
