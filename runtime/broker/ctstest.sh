# ctstest.sh (for pkg.sh, from cts.sh): the CTS packages of data/cts.txt through `am instrument`, every result into O/results.txt
# (RESULT package class#method), RESULT: ok, FAIL, skip (assumption or ignored), crash (the process ended in it)
CTS=${WEGC_CTS:?directory with the CTS APKs}; : > $O/results.txt
mapfile -t LIST < ${CTSLIST:-$CTSD/../data/cts.txt}
for line in "${LIST[@]}"; do read -r apk runner tests <<< "$line"
  case $apk in ''|\#*) continue;; esac
  [ -n "$ONLY" ] && [[ " $ONLY " != *" $apk "* ]] && continue
  # only an APK: what the next one's tests are about
  [ -z "$runner" ] && { $CLI install $CTS/$apk.apk > $O/$apk-install.txt 2>&1 || echo "FAIL $apk install" >> $O/results.txt; continue; }
  p=${runner%%/*}; $CLI install $CTS/$apk.apk > $O/$apk-install.txt 2>&1 || { echo "FAIL $p install" >> $O/results.txt; continue; }
  for m in CAMERA RECORD_AUDIO; do < /dev/null timeout 10 $CLI shell grant $p android.permission.$m > /dev/null 2>&1; done
  # the media files of the package, as its AndroidTest.xml pushes them (bau --cts)
  for d in ${WEGC_CTS_MEDIA:+$WEGC_CTS_MEDIA/$apk-*/}; do [ -d $d ] && mkdir -p $O/run/wegc/run/storage/test && cp -r --reflink=auto $d $O/run/wegc/run/storage/test/; done
  n=0
  for t in $tests; do n=$((n + 1)); f=$O/$apk-$n.txt
    # a crash ends a run: the rest of the class again, without what has been
    skip=; for again in $(seq 25); do
      < /dev/null timeout ${LIMIT:-600} $CLI shell instrument -e class "$t" ${skip:+-e notClass "$skip"} $runner > $f.$again 2>&1
      # the command met the broker as it ended (nothing came): again
      [ -s $f.$again ] || < /dev/null timeout ${LIMIT:-600} $CLI shell instrument -e class "$t" ${skip:+-e notClass "$skip"} $runner > $f.$again 2>&1
      python3 -I $CTSD/ctsresult.py $p $f.$again $O/results.txt > $f.state; grep -q crashed $f.state || break
      skip=$(sed -n 's/^crashed //p' $f.state | head -1); [ -n "$skip" ] || break
      s2=$(awk '{print $3}' $O/results.txt | grep -F "${t%%#*}#" | paste -sd, -); skip=$s2
    done
  done
  $CLI uninstall $p > /dev/null 2>&1
done
python3 -I $CTSD/ctsresult.py compare $O/results.txt $CTSD/../data/cts-exceptions.txt
