#!/bin/bash
# Compiled code (probe.Dexopt) on an assembled tree: the boot image at the first start, code of installed apps, what an
# update, an abort, broken files and an uninstall leave, and what dex2oat's sandbox reaches (dexopttest.sh through pkg.sh).
# usage: dexopt.sh TREE OUTDIR   exit 0 if all pass; OUTDIR/summary.txt
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2)
# the same tree with a replaceable ART (another version; a dex2oat that only tries what it must not)
U=$O/tree2; [ -d $U ] && weg $U > /dev/null; mkdir -p $U $O
for e in $T/*; do ln -s $(readlink -f $e) $U/${e##*/}; done; rm $U/art; cp -a --reflink=auto $(readlink -f $T/art) $U/art; chmod u+w $U/art $U/art/bin $U/art/key
export WEGC_DEXOPT=${WEGC_DEXOPT:-$O/dx}   # in the end an image of this tree is there
for d in $WEGC_DEXOPT $O/dx2; do [ -d $d ] && weg $d > /dev/null; done
TREE2=$U exec bash $T/broker/pkg.sh $T $O $T/broker/dexopttest.sh
