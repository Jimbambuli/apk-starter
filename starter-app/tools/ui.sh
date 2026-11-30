# ui.sh (test host): kleine adb-Helfer fuer die Starter-App-Pruefung (source)
. $HOME/bau/android-sdk/fr1/emu-env.sh
SHOT=$HOME/bau/starter-app-test/bilder; mkdir -p $SHOT
dump() { adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; adb shell cat /sdcard/ui.xml; }
# tap TEXT: erster Knoten mit text= oder content-desc= genau TEXT
tap() {
  local b; b=$(dump | python3 -c '
import sys,re,xml.etree.ElementTree as E
t=sys.argv[1]; r=E.fromstring(sys.stdin.read())
for n in r.iter("node"):
  if n.get("text")==t or n.get("content-desc")==t:
    x1,y1,x2,y2=map(int,re.findall(r"\d+",n.get("bounds"))); print((x1+x2)//2,(y1+y2)//2); break' "$1")
  [ -n "$b" ] || { echo "NICHT GEFUNDEN: $1"; return 1; }
  adb shell input tap $b; sleep ${2:-2}
}
has() { dump | grep -q "$1"; }
texts() { dump | python3 -c '
import sys,xml.etree.ElementTree as E
r=E.fromstring(sys.stdin.read()); print(" | ".join(n.get("text") for n in r.iter("node") if n.get("text")))'; }
shot() { adb exec-out screencap -p > $SHOT/$1.png; echo bild $1; }
