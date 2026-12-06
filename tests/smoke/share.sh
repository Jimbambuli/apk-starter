#!/bin/bash
# Smoke test "share": the "open with" chooser (framework ResolverActivity), the share sheet (AOSP IntentResolver) and the desktop
# targets (ahl.DesktopOpen, a fake portal on the session bus: portalfake.py) with io.github.jimbambuli.ahl.share in gui.sh.
# usage: share.sh TREE OUTDIR    exit 0 if every action passed and the portal got what it should (OUTDIR/summary.txt)
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); B=$(readlink -f $T/broker); ok=0
rm -f $O/portal.log $O/summary.txt
D=io.github.jimbambuli.apkstarter.desktop; C=com.android.intentresolver; A=io.github.jimbambuli.ahl.share
export AHL_SYSAPPS=1 AHL_GUI_HELPER="python3 -I $B/portalfake.py"
# SHARE_PORTAL=impl: a real xdg-desktop-portal on the test's session bus (portalimpl.sh) instead of the fake; what the
# desktop opens is the test desktop's default program (OUTDIR/opened.log)
[ "$SHARE_PORTAL" = impl ] && export AHL_GUI_HELPER="env AHL_IMPL_OPENED=$O/opened.log bash $B/portalimpl.sh $O/impl" && rm -f $O/opened.log
bash $B/gui.sh $T $O/gui $B/sharetest.apk $A 10160 "" \
  "click:Open link=>SH started Open link" wait:4 app:$D "see:Share viewer" "see:Desktop application" shot:resolver "click:Desktop application" wait:1 shot:selected "click:Just once" wait:2 app:$A \
  "click:Open link" wait:4 app:$D shot:second "see:Use a different app" "click:Always" wait:2 app:$A \
  "click:Open link=>SH started Open link" wait:2 \
  "click:Open file=>SH started Open file" wait:2 "click:Open without grant" wait:2 "click:Write mail" wait:2 \
  "click:Share text" wait:6 app:$C shot:chooser "see:Share receiver" "click:E-mail (desktop)" wait:3 app:$A \
  "click:Share file" wait:4 app:$C "click:Desktop application" wait:3 app:$A \
  "click:Share text" wait:4 app:$C "click:Share receiver" wait:2 app:$A "waitlog:SH receiver Hallo Welt" > $O/gui.txt 2>&1
R=$?
cp $O/gui/helper.log $O/portal.log 2>/dev/null
chk() { if grep -qE -- "$2" $3; then echo "ok   $1: $(grep -oE -- "$2" $3 | head -1 | cut -c1-200)"; else echo "FAIL $1   ($2)"; ok=1; fi; }
{
if [ $R = 0 ]; then echo "ok   actions"; else echo "FAIL actions ($O/gui.txt)"; ok=1; fi
chk "resolver" 'SH resolve https com.android.internal.app.ResolverActivity' $O/gui/app.log
if [ "$SHARE_PORTAL" = impl ]; then   # what the real portal gave the test desktop (its program, its mail backend)
I=$O/impl/impl.log; P=$O/opened.log
chk "link to the desktop (real portal)" "OPENED https://example.org/a\\?b=c" $P
chk "file to the desktop (real portal)" "OPENED (file://)?/.*/desktop-open/[a-z0-9]+/bild.png" $P
chk "no file without a grant" "desktop open .*no access to content://io.github.jimbambuli.ahl.share.files/bild.png" $O/gui/broker.log
chk "mail (real portal)" "ComposeEmail .*'addresses': .'a@example.org'.*'body': 'Text'.*'subject': 'Gruss'" $I
chk "shared text as mail (real portal)" "ComposeEmail .*'body': 'Hallo Welt'" $I
n=$(grep -c "OPENED https" $P)
if [ $n = 3 ]; then echo "ok   always: the third link without a question"; else echo "FAIL always ($n links)"; ok=1; fi
chk "shared file (real portal)" "ComposeEmail .*'attachments': \[.*/desktop-open/[a-z0-9]+/bild.png" $I
else
chk "link to the desktop" 'OpenURI https://example.org/a\?b=c' $O/portal.log
chk "file to the desktop" "OpenFile .*/desktop-open/[a-z0-9]+/bild.png same=True bytes=b.*PNG.* .'ask': True" $O/portal.log
chk "no file without a grant" 'desktop open .*no access to content://io.github.jimbambuli.ahl.share.files/bild.png' $O/gui/broker.log
chk "mail" "ComposeEmail .*'addresses': .'a@example.org'.*'body': 'Text'.*'subject': 'Gruss'" $O/portal.log
chk "shared text as mail" "ComposeEmail .*'body': 'Hallo Welt'.*'subject': 'Betreff'" $O/portal.log
n=$(grep -c 'OpenURI https' $O/portal.log)
if [ $n = 3 ]; then echo "ok   always: the third link without a question"; else echo "FAIL always ($n links)"; ok=1; fi
chk "shared file" "ComposeEmail .*'attachment_fds': ..*bild.png same=True|OpenFile .*bild.png" $O/portal.log
fi
} > $O/summary.txt
cat $O/summary.txt; exit $ok
