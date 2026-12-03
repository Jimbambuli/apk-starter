#!/bin/bash
# Smoke test "files": MediaStore of AOSP's MediaProvider with org.wegc.files (saves an own picture and download) and
# org.wegc.files2 (another app: what it sees of them, without and with READ_MEDIA_IMAGES), in gui.sh with the system apps.
# usage: files.sh TREE OUTDIR    exit 0 if every check passed (OUTDIR/summary.txt)
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); B=$(readlink -f $T/broker); ok=0
rm -f $O/summary.txt
export WEGC_SYSAPPS=1 WEGC_HWUI_RENDERER=${WEGC_HWUI_RENDERER-skiagl}
run() {   # NAME PERMS-OF-FILES2
  WEGC_EXTRA="$B/files2.apk org.wegc.files2 10181 $2" WEGC_AM_URL="own,next:org.wegc.files2,probe:@URI" \
    bash $B/gui.sh $T $O/$1 $B/files.apk org.wegc.files 10180 "" "waitlog:FILES done org.wegc.files$" wait:8 > $O/$1.txt 2>&1
  cat $O/$1/run/b/apps/org.wegc.files2.log >> $O/$1/app.log 2>/dev/null
}
run deny ""
run grant "android.permission.READ_MEDIA_IMAGES=granted"
chk() { if grep -qE -- "$2" $3; then echo "ok   $1: $(grep -m1 -oE -- "$2" $3 | cut -c1-160)"; else echo "FAIL $1   ($2)"; ok=1; fi; }
{
L=$O/deny/app.log G=$O/grant/app.log
chk "insert a pending picture" 'FILES own image insert content://media/external_primary/images/media/[0-9]+' $L
chk "publish it" 'FILES own image publish 1' $L
chk "read back: name, size, folder, owner, decoded width" 'FILES own image row org.wegc.files.png [1-9][0-9]* Pictures/WegcFiles/ owner org.wegc.files width 1' $L
chk "a download" 'FILES own download content://media/external_primary/downloads/[0-9]+ path /storage/emulated/0/Download/org.wegc.files.txt' $L
chk "rename the download" 'FILES own download rename 1 path /storage/emulated/0/Download/org.wegc.files-2.txt' $L
chk "delete an own picture: row and file" 'FILES own delete 1 file gone true' $L
chk "without READ_MEDIA_IMAGES: no picture of another app, no download of another app" 'FILES probe images visible 0 downloads visible 0' $L
chk "... its picture not readable" 'FILES probe read refused' $L
chk "... not writable" 'FILES probe write refused' $L
chk "... not deletable" 'FILES probe delete (refused|0)' $L
chk "with READ_MEDIA_IMAGES: the picture, still no download of another app" 'FILES probe images visible [1-9][0-9]* downloads visible 0' $G
chk "... readable" 'FILES probe read ok [1-9][0-9]*' $G
chk "... not writable" 'FILES probe write refused' $G
chk "... not deletable" 'FILES probe delete (refused|0)' $G
chk "both runs to the end" 'FILES done org.wegc.files2' $G
} > $O/summary.txt
cat $O/summary.txt; exit $ok
