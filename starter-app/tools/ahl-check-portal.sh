# AHL check of the starter app (sourced by the runtime's tests/smoke/pkg.sh with AHL_DESKTOP_DATA=portal, LANG=de_CH.UTF-8):
# a desktop portal that never answers GetDesktopEntry (as one whose backend does not respond: each settings call of the
# starter waits for the broker's D-Bus timeout). The list, the data size and the permissions do not wait for that, also
# after the window was closed and opened again (its process stays); nor do the app's settings in the details: the broker
# does not wait for a portal that does not answer. env: AHL_STARTER_APK. Results: $O/summary.txt
ST=io.github.jimbambuli.apkstarter SL=$APPS/io.github.jimbambuli.apkstarter.log
ok=0; R=$O/summary.txt; : > $R
chk() { if eval "$2"; then echo "ok   $1" >> $R; else echo "FAIL $1   ($2)" >> $R; ok=1; fi; }
cat > $O/hangportal.py <<'PY'
from gi.repository import Gio, GLib
N = Gio.DBusNodeInfo.new_for_xml('''<node><interface name="org.freedesktop.portal.DynamicLauncher">
<method name="GetDesktopEntry"><arg type="s" direction="in"/><arg type="s" direction="out"/></method></interface></node>''')
held = []
def call(c, sender, path, itf, m, p, inv): print(m, p.unpack()[0], flush=True); held.append(inv)
Gio.bus_own_name(Gio.BusType.SESSION, 'org.freedesktop.portal.Desktop', 0,
                 lambda c, n: c.register_object('/org/freedesktop/portal/desktop', N.interfaces[0], call, None, None), None, None)
GLib.MainLoop().run()
PY
python3 -I $O/hangportal.py > $O/portal.log 2>&1 & PP=$!
$CLI --install $T/broker/st.apk > $O/install.txt 2>&1
$CLI > $O/start.txt 2>&1; waitlog $SL 'TIME first_frame' 60; sleep 3
drive $ST dump > $O/d1.txt
chk "listed 3 s after the first frame" "grep -q 'Start test' $O/d1.txt"
drive $ST "click:Start test" wait:2 dump > $O/d2.txt
chk "settings in the details within 2 s" "grep -q 'Fensterleiste' $O/d2.txt"
chk "data size within 2 s" "grep -qE 'Datengrösse \| TextView:[0-9]' $O/d2.txt"
chk "permissions within 2 s" "grep -q 'MaterialSwitch:Kamera' $O/d2.txt"
n=$(grep -c first_frame $SL)
drive $ST close wait:2 > /dev/null
$CLI > $O/start2.txt 2>&1; for i in $(seq 100); do [ $(grep -c first_frame $SL) -gt $n ] && break; sleep 0.2; done; sleep 3
drive $ST dump > $O/d3.txt
chk "closed and opened again: listed after 3 s" "grep -q 'Start test' $O/d3.txt"
drive $ST "click:Start test" wait:2 dump > $O/d4.txt
chk "... settings in the details within 2 s" "grep -q 'Fensterleiste' $O/d4.txt"
chk "... in the same process" "[ $(grep -c 'zygote: io.github' $SL) = 1 ]"
chk "the portal was asked" "grep -q GetDesktopEntry $O/portal.log"
kill $PP
cat $R
[ $ok = 0 ]
