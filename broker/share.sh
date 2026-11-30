#!/bin/bash
# Smoke test "share": the "open with" chooser (framework ResolverActivity), the share sheet (AOSP IntentResolver) and the desktop
# targets (probe.DesktopOpen, a fake portal on the session bus: portalfake.py) with org.wegc.share in gui.sh.
# usage: share.sh TREE OUTDIR    exit 0 if every action passed and the portal got what it should (OUTDIR/summary.txt)
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); B=$(readlink -f $T/broker); ok=0
rm -f $O/portal.log $O/summary.txt
D=io.github.jimbambuli.apkstarter.desktop; C=com.android.intentresolver; A=org.wegc.share
export WEGC_SYSAPPS=1 WEGC_GUI_HELPER="python3 -I $B/portalfake.py"
bash $B/gui.sh $T $O/gui $B/sharetest.apk $A 10160 "" \
  "click:Open link=>SH started Open link" wait:4 app:$D "see:Share viewer" "see:Desktop application" shot:resolver "click:Desktop application" wait:1 "click:Just once" wait:2 app:$A \
  "click:Open link" wait:4 app:$D "click:Share viewer" wait:1 "click:Always" wait:2 app:$A "waitlog:SH viewer https://example.org/a\?b=c referrer android-app://org.wegc.share" \
  "click:Open link=>SH viewer" \
  "click:Open file=>SH started Open file" wait:2 "click:Open without grant" wait:2 "click:Write mail" wait:2 \
  "click:Share text" wait:6 app:$C shot:chooser "see:Share receiver" "click:E-mail (desktop)" wait:3 app:$A > $O/gui.txt 2>&1
R=$?
cp $O/gui/helper.log $O/portal.log 2>/dev/null
chk() { if grep -qE -- "$2" $3; then echo "ok   $1: $(grep -oE -- "$2" $3 | head -1 | cut -c1-200)"; else echo "FAIL $1   ($2)"; ok=1; fi; }
{
if [ $R = 0 ]; then echo "ok   actions"; else echo "FAIL actions ($O/gui.txt)"; ok=1; fi
chk "resolver" 'SH resolve https com.android.internal.app.ResolverActivity' $O/gui/app.log
chk "link to the desktop" 'OpenURI https://example.org/a\?b=c' $O/portal.log
chk "file to the desktop" "OpenFile .*/desktop-open/[a-z0-9]+/bild.png same=True bytes=b.*PNG.* .'ask': True" $O/portal.log
chk "no file without a grant" 'desktop open .*no access to content://org.wegc.share.files/bild.png' $O/gui/broker.log
chk "mail" "ComposeEmail .*'addresses': .'a@example.org'.*'body': 'Text'.*'subject': 'Gruss'" $O/portal.log
chk "shared text as mail" "ComposeEmail .*'body': 'Hallo Welt'.*'subject': 'Betreff'" $O/portal.log
chk "always kept" 'viewer' $O/gui/app.log
} > $O/summary.txt
cat $O/summary.txt; exit $ok
