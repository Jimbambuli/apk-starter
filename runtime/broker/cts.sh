#!/bin/bash
# Selected CTS packages (data/cts.txt) on an assembled tree through `am instrument`; known failures: data/cts-exceptions.txt. Not part of the
# tree or the package: `bau --cts` builds the APKs and runs this.
# usage: WEGC_CTS=DIR cts.sh TREE OUTDIR    env ONLY="APK ...", CTSLIST, LIMIT (s for a class)
T=$(readlink -f $1); mkdir -p $2; O=$(readlink -f $2); export CTSD=$(cd "$(dirname "$0")" && pwd -P)
WEGC_HWUI_RENDERER=${WEGC_HWUI_RENDERER-skiagl} bash $T/broker/pkg.sh $T $O $CTSD/ctstest.sh > $O.txt 2>&1; r=$?
grep -E "^(FAIL|cts:)" $O.txt; exit $r
