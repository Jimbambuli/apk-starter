# mkroot.sh W : W/root/system (symlinks: W/system, Digitalis' lib64/bin/etc entries over it) and W/root/apex
W=$1; S=$W/system D=$W/digitalis/system; R=$W/root/system
mkdir -p $R/etc $W/root/apex/com.android.conscrypt
for e in $S/*; do n=${e##*/}; [ $n = etc ] || ln -s $e $R/$n; done
for e in $S/etc/*; do ln -s $e $R/etc/; done
if [ -d $D ]; then
  for n in lib64 bin; do rm $R/$n; ln -s $D/$n $R/$n; done
  ln -sf $D/etc/ld.config.arm64.txt $R/etc/ld.config.arm64.txt
fi
ln -s $W/broker/cacerts $W/root/apex/com.android.conscrypt/cacerts
