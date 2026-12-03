#!/bin/bash
# Smoke test "files": the shared storage and MediaStore of AOSP's MediaProvider with org.wegc.files (saves an own picture
# and download, its own directory) and org.wegc.files2 (another app: what it sees of them, without and with
# READ_MEDIA_IMAGES), in gui.sh with the system apps. The desktop's folders of the test (user-dirs.dirs in the test's
# HOME): Download read and written, Pictures (with desktop.png), Music, Videos read only.
# usage: files.sh TREE OUTDIR    exit 0 if every check passed (OUTDIR/summary.txt)
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); B=$(readlink -f $T/broker); ok=0
rm -f $O/summary.txt
export WEGC_SYSAPPS=1 WEGC_HWUI_RENDERER=${WEGC_HWUI_RENDERER-skiagl}
run() {   # NAME PERMS-OF-FILES2
  local X=$O/$1-desktop
  [ -d $X ] && weg $X > /dev/null; mkdir -p $X/Downloads $X/Pictures $X/Music $X/Videos
  base64 -d <<< iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg== > $X/Pictures/desktop.png
  printf 'XDG_%s_DIR="%s"\n' DOWNLOAD $X/Downloads PICTURES $X/Pictures MUSIC $X/Music VIDEOS $X/Videos > $X/user-dirs.dirs
  WEGC_USER_DIRS=$X/user-dirs.dirs WEGC_EXTRA="$B/files2.apk org.wegc.files2 10181 $2" WEGC_AM_URL="own,ro,ext,next:org.wegc.files2,probe:@URI" \
    bash $B/gui.sh $T $O/$1 $B/files.apk org.wegc.files 10180 "" "waitlog:FILES done org.wegc.files$" wait:25 > $O/$1.txt 2>&1
  cat $O/$1/run/b/apps/org.wegc.files2.log >> $O/$1/app.log 2>/dev/null
}
if [ "$FILES_ONLY" != pick ]; then   # FILES_ONLY=pick: only the file picker (tests of the test)
run deny ""
run grant "android.permission.READ_MEDIA_IMAGES=granted"
fi
# the file picker (DocumentsUI, ExternalStorageProvider): a text file of the desktop's Downloads picked, changed, saved, its access
# kept (persisted Uri permission); the broker again (data kept): opened with the kept access only
X=$O/pick-desktop; [ -d $X ] && weg $X > /dev/null; mkdir -p $X/Downloads; echo hallo > $X/Downloads/note.txt
printf 'XDG_DOWNLOAD_DIR="%s"\n' $X/Downloads > $X/user-dirs.dirs
WEGC_USER_DIRS=$X/user-dirs.dirs WEGC_AM_URL=pick bash $B/gui.sh $T $O/pick $B/files.apk org.wegc.files 10180 "" wait:6 app:com.android.documentsui \
  "click:Show roots" wait:2 "click:Internal storage" wait:3 "dclick:Download" wait:3 dump shot:picker "dclick:note.txt" wait:5 app:org.wegc.files "waitlog:FILES pick" > $O/pick.txt 2>&1
mkdir -p $O/pick-logs; cp $O/pick/*.log $O/pick/run/b/apps/*.log $O/pick-logs/ 2>/dev/null; cp $O/pick/app.log $O/pick-app.log 2>/dev/null
WEGC_KEEP=1 WEGC_USER_DIRS=$X/user-dirs.dirs WEGC_AM_URL=reopen bash $B/gui.sh $T $O/pick $B/files.apk org.wegc.files 10180 "" "waitlog:FILES reopen" > $O/reopen.txt 2>&1
chk() { if grep -qE -- "$2" $3; then echo "ok   $1: $(grep -m1 -oE -- "$2" $3 | cut -c1-160)"; else echo "FAIL $1   ($2)"; ok=1; fi; }
{
L=$O/deny/app.log G=$O/grant/app.log
chk "insert a pending picture" 'FILES own image insert content://media/external_primary/images/media/[0-9]+' $L
chk "publish it" 'FILES own image publish 1' $L
chk "read back: name, size, folder, owner, decoded width" 'FILES own image row org.wegc.files.png [1-9][0-9]* DCIM/WegcFiles/ owner org.wegc.files width 1' $L
chk "a download" 'FILES own download content://media/external_primary/downloads/[0-9]+ path /storage/emulated/0/Download/org.wegc.files.txt' $L
chk "rename the download" 'FILES own download rename 1 path /storage/emulated/0/Download/org.wegc.files-2.txt' $L
chk "... it is in the desktop's Downloads" "true" <(test -s $O/deny-desktop/Downloads/org.wegc.files-2.txt && echo true)
chk "delete an own picture: row and file" 'FILES own delete 1 file gone true' $L
chk "Pictures (the desktop's, read only): a picture is refused" 'FILES ro refused' $L
chk "... nothing landed there" "true" <(test -z "$(ls $O/deny-desktop/Pictures | grep -v desktop.png)" && echo true)
chk "its own directory by path" 'FILES ext /storage/emulated/0/Android/data/org.wegc.files/files/own.txt 3 media dir true' $L
chk "without READ_MEDIA_IMAGES: no picture of another app or the desktop, no download of another app" 'FILES probe images visible 0 downloads visible 0' $L
chk "... its picture not readable" 'FILES probe read refused' $L
chk "... not writable" 'FILES probe write refused' $L
chk "... not deletable" 'FILES probe delete (refused|0)' $L
chk "... nothing of the shared storage by path but its own directories" 'FILES probe path exists false readable false list \[Android\]' $L
chk "with READ_MEDIA_IMAGES: the desktop's picture (volume scan)" 'FILES probe desktop picture visible 1' $G
chk "... and the other app's picture, still no download of another app" 'FILES probe images visible [2-9] downloads visible 0' $G
chk "... readable" 'FILES probe read ok [1-9][0-9]*' $G
chk "... not writable" 'FILES probe write refused' $G
chk "... not deletable" 'FILES probe delete (refused|0)' $G
chk "... by path, read only: its media folders (DCIM, Pictures)" 'FILES probe path exists true readable true' $G
chk "both runs to the end" 'FILES done org.wegc.files2' $G
chk "file picker: a file of the desktop's Downloads picked, read, saved, its access kept" 'FILES pick content://[^ ]+ read hallo saved persisted 1' $O/pick-app.log
chk "... the change is in the desktop's file" "true" <(printf 'hallo\n+edited\n' | cmp -s - $X/Downloads/note.txt && echo true)
chk "... after a restart: opened again with the kept access" 'FILES reopen kept true read hallo\|\+edited\|' $O/pick/app.log
} > $O/summary.txt
cat $O/summary.txt; exit $ok
