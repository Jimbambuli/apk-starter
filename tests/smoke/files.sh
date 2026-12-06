#!/bin/bash
# Smoke test "files": the shared storage and MediaStore of AOSP's MediaProvider with io.github.jimbambuli.ahl.files (saves an own picture
# and download, its own directory) and io.github.jimbambuli.ahl.files2 (another app: what it sees of them, without and with
# READ_MEDIA_IMAGES), in gui.sh with the system apps. The desktop's folders of the test (user-dirs.dirs in the test's
# HOME): Download read and written, Pictures (with desktop.png), Music, Videos read only. The file picker (DocumentsUI),
# DownloadManager (AOSP's DownloadProvider) with a local HTTP server, a WebView's file input and download.
# usage: files.sh TREE OUTDIR    exit 0 if every check passed (OUTDIR/summary.txt)
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); B=$(readlink -f $T/broker); ok=0
rm -f $O/summary.txt
export AHL_SYSAPPS=1 AHL_HWUI_RENDERER=${AHL_HWUI_RENDERER-skiagl}
run() {   # NAME PERMS-OF-FILES2
  local X=$O/$1-desktop
  [ -d $X ] && weg $X > /dev/null; mkdir -p $X/Downloads $X/Pictures $X/Music $X/Videos
  base64 -d <<< iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg== > $X/Pictures/desktop.png
  printf 'XDG_%s_DIR="%s"\n' DOWNLOAD $X/Downloads PICTURES $X/Pictures MUSIC $X/Music VIDEOS $X/Videos > $X/user-dirs.dirs
  AHL_USER_DIRS=$X/user-dirs.dirs AHL_EXTRA="$B/files2.apk io.github.jimbambuli.ahl.files2 10181 $2" AHL_AM_URL="own,ro,ext,next:io.github.jimbambuli.ahl.files2,probe:@URI" \
    bash $B/gui.sh $T $O/$1 $B/files.apk io.github.jimbambuli.ahl.files 10180 "" "waitlog:FILES done io.github.jimbambuli.ahl.files$" wait:25 > $O/$1.txt 2>&1
  cat $O/$1/run/log/io.github.jimbambuli.ahl.files2.log >> $O/$1/app.log 2>/dev/null
}
part() { [ -z "$FILES_ONLY" ] || [ "$FILES_ONLY" = $1 ]; }   # FILES_ONLY=media|dl|web|other|pick: only that part (tests of the test)
if part media; then
run deny ""
run grant "android.permission.READ_MEDIA_IMAGES=granted"
fi
# DownloadManager (AOSP's DownloadProvider): a file of a local HTTP server into the desktop's Downloads, a notification
# when done; another app does not get it (content://downloads); then picked in DocumentsUI's root "Downloads"
# (DownloadStorageProvider)
if part dl; then
X=$O/dl-desktop; [ -d $X ] && weg $X > /dev/null; mkdir -p $X/Downloads $X/srv; echo "hallo download" > $X/srv/dl.txt
printf 'XDG_DOWNLOAD_DIR="%s"\n' $X/Downloads > $X/user-dirs.dirs
python3 -I -u -m http.server 0 --bind 127.0.0.1 --directory $X/srv > $O/http.log 2>&1 & HP=$!
for i in $(seq 50); do PORT=$(grep -om1 'port [0-9]*' $O/http.log | cut -d' ' -f2); [ -n "$PORT" ] && break; sleep 0.1; done
AHL_USER_DIRS=$X/user-dirs.dirs AHL_EXTRA="$B/files2.apk io.github.jimbambuli.ahl.files2 10181" AHL_AM_URL="dl:http://127.0.0.1:$PORT/dl.txt,next:io.github.jimbambuli.ahl.files2,dlprobe:@DL" \
  bash $B/gui.sh $T $O/dl $B/files.apk io.github.jimbambuli.ahl.files 10180 "" "waitlog:FILES done io.github.jimbambuli.ahl.files$" wait:10 > $O/dl.txt 2>&1
cat $O/dl/run/log/io.github.jimbambuli.ahl.files2.log >> $O/dl/app.log 2>/dev/null; mkdir -p $O/dl-logs; cp $O/dl/*.log $O/dl/run/log/*.log $O/dl-logs/ 2>/dev/null
AHL_KEEP=1 AHL_USER_DIRS=$X/user-dirs.dirs AHL_AM_URL=pick bash $B/gui.sh $T $O/dl $B/files.apk io.github.jimbambuli.ahl.files 10180 "" wait:6 app:com.android.documentsui \
  "click:Show roots" wait:2 "click:Downloads" wait:3 dump shot:downloads "dclick:ahl-dl.txt" wait:5 app:io.github.jimbambuli.ahl.files "waitlog:FILES pick" > $O/dlpick.txt 2>&1
kill $HP
fi
# WebView (io.github.jimbambuli.ahl.web): <input type=file> -> onShowFileChooser -> GET_CONTENT in DocumentsUI, the page reads the file;
# a download link of the page -> DownloadListener -> DownloadManager into the desktop's Downloads
if part web; then
X=$O/web-desktop; [ -d $X ] && weg $X > /dev/null; mkdir -p $X/Downloads $X/srv; echo "hallo picked" > $X/Downloads/page.txt; echo "hallo web" > $X/srv/dl.bin
printf 'XDG_DOWNLOAD_DIR="%s"\n' $X/Downloads > $X/user-dirs.dirs
python3 -I -u -m http.server 0 --bind 127.0.0.1 --directory $X/srv > $O/http-web.log 2>&1 & HP=$!
for i in $(seq 50); do PORT=$(grep -om1 'port [0-9]*' $O/http-web.log | cut -d' ' -f2); [ -n "$PORT" ] && break; sleep 0.1; done
AHL_WEBVIEW=1 AHL_USER_DIRS=$X/user-dirs.dirs AHL_AM_URL="file:///android_asset/test.html?dl=http://127.0.0.1:$PORT/dl.bin" \
  bash $B/gui.sh $T $O/web $T/broker/web.apk io.github.jimbambuli.ahl.web 10124 "" "waitlog:WEB TARGET file" "tap:WEB TARGET file (\d+) (\d+)=>WEB chooser" wait:4 \
  app:com.android.documentsui "click:Show roots" wait:2 "click:Internal storage" wait:3 "dclick:Download" wait:3 shot:webpick "dclick:page.txt" wait:4 \
  app:io.github.jimbambuli.ahl.web "waitlog:CONSOLE FILE" "tap:WEB TARGET dl (\d+) (\d+)=>WEB download " "waitlog:WEB download done" > $O/web.txt 2>&1
kill $HP
fi
# DocumentsUI's root "Other files" (the broker's provider OtherFiles): a folder outside the shared storage, given by the
# desktop's file chooser (natively portalfake.py; in the Flatpak a real xdg-desktop-portal with portalimpl.py and the
# document portal); in it OPEN_DOCUMENT, CREATE_DOCUMENT, OPEN_DOCUMENT_TREE and GET_CONTENT one after the other; then
# another app tries the picked document without a grant
if part other; then
# natively the broker sees only the desktop's shared folders (a folder elsewhere would need the document portal, which
# exports only for sandboxed apps): there a folder in Downloads; in the Flatpak one outside them (through the document portal)
X=$O/other-desktop; [ -d $X ] && weg $X > /dev/null; mkdir -p $X/Downloads
if [ -n "$AHL_BOX" ]; then EL=$X/Elsewhere; H="bash $B/portalimpl.sh $O/other-portal documents"; export AHL_IMPL_CHOOSE=file://$EL
else EL=$X/Downloads/Elsewhere; H="python3 -I $B/portalfake.py $O/no"; export AHL_FAKE_CHOOSE=file://$EL; fi
mkdir -p $EL; echo "hallo other" > $EL/other.txt; printf 'XDG_DOWNLOAD_DIR="%s"\n' $X/Downloads > $X/user-dirs.dirs
GO=(app:com.android.documentsui "click:Show roots" wait:2 "click:Other files" wait:4 "dclick:Elsewhere" wait:3)
AHL_GUI_HELPER=$H AHL_USER_DIRS=$X/user-dirs.dirs AHL_EXTRA="$B/files2.apk io.github.jimbambuli.ahl.files2 10181" AHL_AM_URL=pick,create,tree,get,next:io.github.jimbambuli.ahl.files2,openprobe:@PICK \
  bash $B/gui.sh $T $O/other $B/files.apk io.github.jimbambuli.ahl.files 10180 "" wait:6 \
  "${GO[@]}" shot:other "dclick:other.txt" wait:5 app:io.github.jimbambuli.ahl.files "waitlog:FILES pick" \
  "${GO[@]}" dump "click:Save" wait:5 app:io.github.jimbambuli.ahl.files "waitlog:FILES create" \
  "${GO[@]}" "click:Use this folder" wait:2 dump "click:Allow" wait:5 app:io.github.jimbambuli.ahl.files "waitlog:FILES tree" \
  "${GO[@]}" "dclick:other.txt" wait:5 app:io.github.jimbambuli.ahl.files "waitlog:FILES get" wait:6 > $O/other.txt 2>&1
cat $O/other/run/log/io.github.jimbambuli.ahl.files2.log >> $O/other/app.log 2>/dev/null
unset AHL_IMPL_CHOOSE AHL_FAKE_CHOOSE
fi
if part pick; then
# the file picker (DocumentsUI, ExternalStorageProvider): a text file of the desktop's Downloads picked, changed, saved, its access
# kept (persisted Uri permission); the broker again (data kept): opened with the kept access only
X=$O/pick-desktop; [ -d $X ] && weg $X > /dev/null; mkdir -p $X/Downloads; echo hallo > $X/Downloads/note.txt
printf 'XDG_DOWNLOAD_DIR="%s"\n' $X/Downloads > $X/user-dirs.dirs
AHL_USER_DIRS=$X/user-dirs.dirs AHL_AM_URL=pick bash $B/gui.sh $T $O/pick $B/files.apk io.github.jimbambuli.ahl.files 10180 "" wait:6 app:com.android.documentsui \
  "click:Show roots" wait:2 "click:Internal storage" wait:3 "dclick:Download" wait:3 dump shot:picker "dclick:note.txt" wait:5 app:io.github.jimbambuli.ahl.files "waitlog:FILES pick" > $O/pick.txt 2>&1
mkdir -p $O/pick-logs; cp $O/pick/*.log $O/pick/run/log/*.log $O/pick-logs/ 2>/dev/null; cp $O/pick/app.log $O/pick-app.log 2>/dev/null
AHL_KEEP=1 AHL_USER_DIRS=$X/user-dirs.dirs AHL_AM_URL=reopen bash $B/gui.sh $T $O/pick $B/files.apk io.github.jimbambuli.ahl.files 10180 "" "waitlog:FILES reopen" > $O/reopen.txt 2>&1
fi
if part space; then
AHL_AM_URL=space bash $B/gui.sh $T $O/space $B/files.apk io.github.jimbambuli.ahl.files 10180 "" "waitlog:FILES (space|space:.*error)" > $O/space.txt 2>&1
fi
chk() { if grep -qE -- "$2" $3; then echo "ok   $1: $(grep -m1 -oE -- "$2" $3 | cut -c1-160)"; else echo "FAIL $1   ($2)"; ok=1; fi; }
{
L=$O/deny/app.log G=$O/grant/app.log
# the internal volume (UUID_DEFAULT) for the app's cache; StatFs within 64 MB of df of the data dir, allocatable that less
# the low reserve (StorageManager.getStorageLowBytes: at most 500 MB); its files dir in the shared storage: the same volume
chk "free space: the volume of the app's cache and external files dir, allocatable and StatFs as df of the data dir" true <(sed -n 's/.*FILES space //p' $O/space/app.log |
  awk -v df=$(df -B1 --output=avail $O | tail -1) '$2 == "41217664-9172-527a-b3d5-edabb50a7d69" && $8 == $2 && $6-df < 67108864 && df-$6 < 67108864 && $4 <= $6 && $4 > $6-536870912 { print "true" }')
chk "insert a pending picture" 'FILES own image insert content://media/external_primary/images/media/[0-9]+' $L
chk "publish it" 'FILES own image publish 1' $L
chk "read back: name, size, folder, owner, decoded width" 'FILES own image row io.github.jimbambuli.ahl.files.png [1-9][0-9]* DCIM/AhlFiles/ owner io.github.jimbambuli.ahl.files width 1' $L
chk "a download" 'FILES own download content://media/external_primary/downloads/[0-9]+ path /storage/emulated/0/Download/io.github.jimbambuli.ahl.files.txt' $L
chk "rename the download" 'FILES own download rename 1 path /storage/emulated/0/Download/io.github.jimbambuli.ahl.files-2.txt' $L
chk "... it is in the desktop's Downloads" "true" <(test -s $O/deny-desktop/Downloads/io.github.jimbambuli.ahl.files-2.txt && echo true)
chk "delete an own picture: row and file" 'FILES own delete 1 file gone true' $L
chk "Pictures (the desktop's, read only): a picture is refused" 'FILES ro refused' $L
chk "... nothing landed there" "true" <(test -z "$(ls $O/deny-desktop/Pictures | grep -v desktop.png)" && echo true)
chk "its own directory by path" 'FILES ext /storage/emulated/0/Android/data/io.github.jimbambuli.ahl.files/files/own.txt 3 media dir true' $L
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
chk "both runs to the end" 'FILES done io.github.jimbambuli.ahl.files2' $G
chk "file picker: a file of the desktop's Downloads picked, read, saved, its access kept" 'FILES pick content://[^ ]+ read hallo saved persisted 1' $O/pick-app.log
chk "... the change is in the desktop's file" "true" <(printf 'hallo\n+edited\n' | cmp -s - $X/Downloads/note.txt && echo true)
chk "... after a restart: opened again with the kept access" 'FILES reopen kept true read hallo\|\+edited\|' $O/pick/app.log
E=$O/other/app.log D=$EL
chk "Other files: the desktop's file chooser asked for a folder" "OpenFile .*'directory': True" <(cat $O/other/helper.log $O/other-portal/impl.log 2>/dev/null)
chk "... OPEN_DOCUMENT: a file of that folder picked, read, saved" 'FILES pick content://io.github.jimbambuli.apkstarter.desktop.documents/document/[^ ]+ read hallo other saved' $E
chk "... the change is in the desktop's file" "true" <(printf 'hallo other\n+edited\n' | cmp -s - $D/other.txt && echo true)
chk "... CREATE_DOCUMENT: a new file in that folder" 'FILES create content://io.github.jimbambuli.apkstarter.desktop.documents/document/[^ ]+ written' $E
chk "... it is in the desktop's folder" "true" <(grep -qx created $D/created.txt 2>/dev/null && echo true)
chk "... OPEN_DOCUMENT_TREE: the folder's children, a file made in it" 'FILES tree content://io.github.jimbambuli.apkstarter.desktop.documents/tree/[^ ]+ children \[created.txt, other.txt\] made content://' $E
chk "... it is in the desktop's folder" "true" <(grep -qx tree $D/tree.txt 2>/dev/null && echo true)
chk "... GET_CONTENT: the file read" 'FILES get content://io.github.jimbambuli.apkstarter.desktop.documents/document/[^ ]+ read hallo other' $E
chk "another app: the picked document without a grant refused" 'FILES openprobe refused' $E
D=$O/dl-logs/app.log
chk "DownloadManager: a file of a local HTTP server, done (ACTION_DOWNLOAD_COMPLETE)" 'FILES dl complete broadcast [0-9]+$' $D
chk "... its row (content://downloads): successful, size, in Download" 'FILES dl row status 8 bytes 15 local file:///storage/emulated/0/Download/ahl-dl.txt' $D
chk "... read through DownloadManager" 'FILES dl file content://downloads/[^ ]+ type text/plain read hallo download' $D
chk "... it is in the desktop's Downloads" "true" <(grep -qx 'hallo download' $O/dl-desktop/Downloads/ahl-dl.txt 2>/dev/null && echo true)
chk "... a notification of DownloadProvider" 'NOTIFY [0-9]+ .*ahl-dl.txt' $O/dl-logs/notify.log
chk "another app: that download not in content://downloads" 'FILES dlprobe (rows 0|query refused)' $D
chk "... not readable" 'FILES dlprobe read refused' $D
W=$O/web/app.log
chk "WebView <input type=file>: the app's chooser intent" 'WEB chooser android.intent.action.GET_CONTENT text/plain' $W
chk "... a file of the desktop's Downloads picked in DocumentsUI, read by the page" 'WEB CONSOLE FILE page.txt hallo picked' $W
chk "WebView download link: DownloadManager" 'WEB download http://127.0.0.1:[0-9]+/dl.bin application/octet-stream as dl.bin id [0-9]+' $W
chk "... done, the file read" 'WEB download done [0-9]+ local file:///storage/emulated/0/Download/dl.bin read hallo web' $W
chk "... it is in the desktop's Downloads" "true" <(grep -qx 'hallo web' $O/web-desktop/Downloads/dl.bin 2>/dev/null && echo true)
chk "DocumentsUI root Downloads (DownloadStorageProvider): the download picked, read, saved" 'FILES pick content://com.android.providers.downloads.documents/[^ ]+ read hallo download saved' $O/dl/app.log
} > $O/summary.txt
cat $O/summary.txt; exit $ok
