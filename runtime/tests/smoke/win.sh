#!/bin/bash
# Smoke test "win": windows of an app on the desktop (io.github.jimbambuli.ahl.win), at the scales 1, 1.5 and 2: dialogs, panels and dialog-themed
# activities with a shadow lie where they are clicked, a translucent activity shows the one below it, nothing is relaunched at the
# start, and once when a drag of the window's edge (through several buckets of its resources) ends. Parts minimize (W1), header (W2, our own app header: only where the desktop draws no frame), bar (A3, the window bar setting), buttons (9d, the desktop's button order), back (W3), client (W1: what an activity asks of its activity client controller), widget (W3, app widgets),
# touch (W7, fingers through fake-input), capture (W8, pointer capture), outputs (W9, two outputs), clear (W11, CLEAR_TOP/CLEAR_TASK), translucent (W14), dnd (W10, drops from the desktop, WIN_DND=0), a11y (W13, node queries of a UiAutomation, WIN_A11Y=0), atspi (W13 b, an assistive technology through AT-SPI, WIN_ATSPI=0), stylus (W15, tablet-v2 tools of the stylus test compositor, WIN_STYLUS=0), keys (the desktop's layout, WIN_KEYS=0), icon (W6) and look (W5a), each off with WIN_OUTPUTS=0, WIN_CLEAR=0, WIN_TRANSLUCENT=0, WIN_MINIMIZE=0, WIN_HEADER=0, WIN_BAR=0, WIN_BUTTONS=0, WIN_BACK=0, WIN_CLIENT=0, WIN_WIDGET=0, WIN_TOUCH=0,
# WIN_CAPTURE=0, WIN_ICON=0, WIN_DESK=0 (desk: W2b, "with Back" in the desktop's style), WIN_LOOK=0 (look with the accent color, W5b).
# env WIN_ICONS: a directory with Breeze's icon theme for desk-kde where the machine has none (the user's own themes, gui.sh AHL_USER_ICONS).
# env WIN_GUESTS="mutter phoc": also under these guest compositors (gui.sh AHL_COMPOSITOR, AHL_COMPOSITOR_ENV): first frame.
# usage: win.sh TREE OUTDIR    exit 0 if the checks pass (OUTDIR/summary.txt)
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); ok=0; : > $O/summary.txt
chk() { if eval "$2"; then echo "ok   $S $1" >> $O/summary.txt; else echo "FAIL $S $1" >> $O/summary.txt; ok=1; fi; }
for S in ${SCALES:-1 1.5 2}; do
  G=$O/gui-$S; L=$G/app.log; D=$G/drive.txt
  AHL_SCALE=$S AHL_W=2560 AHL_H=1600 AHL_HWUI_RENDERER=skiagl bash $T/broker/gui.sh $T $G $T/broker/win.apk io.github.jimbambuli.ahl.win 10182 "" \
    "waitlog:WINT create Main" "clickcolor:aa0000=>WINT click dialog" "clickcolor:ff8800=>WINT click in dialog" \
    "clickcolor:00aa00=>WINT click popup" "clickcolor:88ff00=>WINT click in popup" \
    "clickcolor:0000aa=>WINT click asks" wait:1 color:142952=2 shot:asks "clickcolor:ff00ff=>WINT click in asks" \
    "clickcolor:00aaaa=>WINT click floats" wait:1 shot:floats "clickcolor:00ff88=>WINT click in floats" \
    "clickcolor:aa00aa=>WINT click over" wait:1 color:3366cc=3 shot:over "clickcolor:8800ff=>WINT click in over" "clickcolor:88ff00=>WINT click in popup" \
    "clickcolor:663300=>WINT click end over" wait:1 edge:420 wait:1 \
    "clickcolor:557733=>WINT click later" wait:6 shot:later "clickcolor:8800ff=>WINT click in over" "clickcolor:88ff00=>WINT click in popup" "clickcolor:663300=>WINT click end over" > $O/gui-$S.txt 2>&1
  chk "dialog with a shadow: the click meets what is shown" "grep -q 'WINT click in dialog' $L"
  chk "dialog has surface insets" "grep -qE 'WIN .*type=2 .* as wl_subsurface at .* insets [1-9]' $L"
  chk "panel with a shadow" "grep -q 'WINT click in popup' $L"
  chk "translucent activity with a dialog: the one below, dimmed once" "grep -q 'PASS color:142952' $D && grep -q 'WINT click in asks' $L"
  chk "dialog-themed activity" "grep -q 'WINT click in floats' $L"
  chk "translucent activity: the one below, its own panel" "grep -q 'PASS color:3366cc' $D && [ \$(grep -c 'WINT click in popup' $L) -ge 2 ]"
  chk "no window of their own" "[ \$(grep -cE 'WIN add .*toplevel.*(Asks|Floats|Over)' $L) = 0 ]"
  chk "the one below finishes: the translucent one goes on in a window" "[ \$(grep -c 'WINT click end over' $L) = 2 ] && [ \$(grep -c 'WINT click in popup' $L) = 3 ]"
  chk "right density from the start" "[ \"\$(grep -ohE 'create Main density [0-9]+' $L | sort -u)\" = 'create Main density $(awk "BEGIN{print 160*$S}")' ]"
  if grep -q "decoration client_side" $L; then echo "info $S relaunch at the end of a drag: not checked (the compositor draws no frame: client_side)" >> $O/summary.txt
  else chk "relaunches: one, at the end of the drag" "[ \$(grep -cE 'WIN [0-9]+ relaunch' $L) = 1 ] && grep -qE 'relaunch .*CONFIG_SCREEN_SIZE' $L"; fi
  chk "not a phone (the desktop offers minimize, W4): multi-window (freeform)" "grep -q 'WINT mode Main multi-window' $L && ! grep -q 'a phone.s task' $L"
  # app header (W2): no window bar chosen = "with Back" (A3, as 0.9.5): our header with Back, client_side asked for (the desktop's frame: bar-system)
  chk "none chosen: own header with Back, client_side, caption inset of its height" "grep -q 'header with Back' $L && grep -q 'decoration client_side' $L && grep -qE 'WIN [0-9]+ caption [0-9]+ px shown' $L && grep -qE 'WINT insets Main caption [1-9]' $L"
  chk "no crash" "! grep -aqE 'FATAL EXCEPTION|Fatal signal' $L && ! grep -q 'protocol error' $L"
done
if [ "$WIN_MINIMIZE" != 0 ]; then   # minimized (KWin says "suspended"): onStop, shown again: onRestart/onResume (W1)
  S=minimize; G=$O/gui-$S; L=$G/app.log
  AHL_HWUI_RENDERER=skiagl bash $T/broker/gui.sh $T $G $T/broker/win.apk io.github.jimbambuli.ahl.win 10182 "" "waitlog:WINT resume Main" \
    minimize:1 wait:2 minimize:0 wait:2 "clickcolor:224466=>WINT moveTaskToBack true" wait:2 minimize:0 wait:2 "clickcolor:aa0000=>WINT click dialog" > $O/gui-$S.txt 2>&1
  N=2   # KWin: its "suspended" means minimized, whoever draws the frame (server_side or our own caption, client_side)
  chk "the compositor is known as KWin" "grep -q 'WAYLAND compositor KWin' $L"
  chk "minimized by the desktop, then by moveTaskToBack: stopped $N times" "[ \$(grep -c 'WINT stop Main' $L) = $N ]"
  chk "shown again: restarted and resumed" "[ \$(grep -c 'WINT restart Main' $L) = $N ] && [ \$(grep -c 'WINT resume Main' $L) = $((N + 1)) ]"
  chk "moveTaskToBack through the broker" "grep -q 'broker: moveActivityTaskToBack' $G/broker.log && grep -q 'minimize (moveTaskToBack)' $L"
  chk "takes clicks again afterwards" "grep -q 'WINT click dialog' $L"
  chk "no crash" "! grep -aqE 'FATAL EXCEPTION|Fatal signal' $L && ! grep -q 'protocol error' $L"
fi
if [ "$WIN_HEADER" != 0 ]; then   # our app header's buttons and drag (W2 b), where the desktop draws no frame (client_side)
  S=header; G=$O/gui-$S; L=$G/app.log; B="btn,272,1,sleep,40,btn,272,0"   # positions: logical px from the window's top left / right edge
  AHL_HWUI_RENDERER=skiagl bash $T/broker/gui.sh $T $G $T/broker/win.apk io.github.jimbambuli.ahl.win 10182 "" "waitlog:WINT resume Main" \
    "fake:at,-82,20,$B=>header: maximize" wait:1 "fake:at,-82,20,$B=>header: restore" wait:1 \
    "fake:at,300,20,$B,sleep,60,$B=>header: (maximize|restore)" wait:1 "fake:at,300,20,$B,sleep,60,$B=>header: (maximize|restore)" wait:1 \
    "fake:at,300,20,btn,272,1,sleep,60,at,330,40,sleep,60,at,360,60,sleep,60,btn,272,0=>header: move" wait:1 \
    "fake:at,-134,20,$B=>WINT stop Main" wait:1 minimize:0 wait:2 "fake:at,-30,20,$B=>header: close" wait:2 > $O/gui-$S.txt 2>&1
  if grep -q "decoration server_side" $L; then echo "info $S frame from the desktop (server_side): no own header" >> $O/summary.txt
  else
    chk "maximize button: maximized by the desktop, again: restored" "grep -q 'PASS fake:at,-82,20,.*header: maximize' $G/drive.txt && grep -q 'PASS fake:at,-82,20,.*header: restore' $G/drive.txt && grep -qE 'configure [0-9]+x[0-9]+ states=9' $L"
    chk "double click on the header: maximize, restore" "[ \$(grep -c 'PASS fake:at,300,20,btn,272,1,sleep,40' $G/drive.txt) = 2 ]"
    chk "drag on the header: the desktop moves the window" "grep -q 'PASS fake:at,300,20,btn,272,1,sleep,60' $G/drive.txt"
    chk "minimize button: stopped, shown again: resumed" "grep -q 'header: minimize' $L && grep -q 'WINT restart Main' $L"
    chk "close button: the activity finishes" "grep -q 'header: close' $L && grep -qE 'WINT (destroy|stop) Main' $L"
    chk "no crash" "! grep -aqE 'FATAL EXCEPTION|Fatal signal' $L && ! grep -q 'protocol error' $L"
  fi
fi
if [ "$WIN_BAR" != 0 ]; then   # the app's window bar (A3): "with Back" = our header with a Back button, also where the desktop would draw the frame; "from the system" = no header of ours
  S=bar-back; G=$O/gui-$S; L=$G/app.log
  AHL_APP_CONFIG="bar back" AHL_HWUI_RENDERER=skiagl bash $T/broker/gui.sh $T $G $T/broker/win.apk io.github.jimbambuli.ahl.win 10182 "" "waitlog:WINT resume Main" \
    "fake:at,22,20,btn,272,1,sleep,40,btn,272,0=>WINT back Main" > $O/gui-$S.txt 2>&1
  chk "with Back: our header with its Back button, client_side asked for" "grep -q 'header with Back' $L && grep -qE 'WIN [0-9]+ caption [0-9]+ px shown' $L && grep -q 'decoration client_side' $L"
  chk "with Back: colors of WMShell's themed header (light app, focused), Back as minimize" "grep -qE 'header colors light, focused background #ff[0-9a-f]{6} foreground #ff[0-9a-f]{6} alpha 255 .*Back as minimize' $L"
  chk "tall headers (ENABLE_TALL_APP_HEADERS, bp4a): window buttons 48 x 48 dp, padding 12 dp" "grep -q 'header buttons 48x48 px padding 12 (tall headers)' $L"
  chk "with Back: a click is KEYCODE_BACK at the activity" "grep -q 'header: back' $L && grep -q 'INPUT back (header)' $L && grep -q 'WINT back Main' $L"
  chk "no crash" "! grep -aqE 'FATAL EXCEPTION|Fatal signal' $L && ! grep -q 'protocol error' $L"
  S=bar-system; G=$O/gui-$S; L=$G/app.log
  AHL_APP_CONFIG="bar system" AHL_HWUI_RENDERER=skiagl bash $T/broker/gui.sh $T $G $T/broker/win.apk io.github.jimbambuli.ahl.win 10182 "" "waitlog:WINT resume Main" wait:1 \
    edge:420 wait:2 > $O/gui-$S.txt 2>&1
  chk "from the system: no header of ours, no caption inset" "grep -q 'WINT insets Main caption 0' $L && ! grep -qE 'WIN [0-9]+ caption ' $L"
  if grep -q "decoration client_side" $L; then echo "info $S relaunch at the end of a drag: not checked (the compositor draws no frame: client_side)" >> $O/summary.txt
  else chk "relaunches: one, at the end of the drag" "[ \$(grep -cE 'WIN [0-9]+ relaunch' $L) = 1 ] && grep -qE 'relaunch .*CONFIG_SCREEN_SIZE' $L"; fi
  # "+ navigation bar": SystemUI's three-button bar at the bottom (Back, Home; Recents hidden without an overview), the app's navigationBars inset
  S=bar-nav; G=$O/gui-$S; L=$G/app.log; B="btn,272,1,sleep,40,btn,272,0"
  AHL_APP_CONFIG="bar nav" AHL_HWUI_RENDERER=skiagl bash $T/broker/gui.sh $T $G $T/broker/win.apk io.github.jimbambuli.ahl.win 10182 "" "waitlog:WINT resume Main" wait:1 shot:nav \
    "clickcolor:339966=>WINT click glass" wait:2 "clickcolor:00ccff=>WINT click glass dialog" "waitlog:WINT info" "clickcolor:ff8800=>WINT click in dialog" "clickcolor:663366=>WINT click end glass" wait:1 \
    "fake:at,30%,-24,$B=>WINT back Main" wait:1 "fake:tdown,0,30%,-24,tframe,sleep,50,tup,0,tframe=>INPUT back .nav" wait:1 \
    edge:420 wait:2 "fake:at,30%,-24,$B=>WINT back Main" wait:1 "fake:at,50%,-24,$B=>WINT stop Main" wait:1 > $O/gui-$S.txt 2>&1
  chk "+ navigation bar: SystemUI's bar at the bottom (Back, Home; Recents hidden: no overview), navigationBars inset of its height" "grep -qE 'navigation bar [0-9]+ px shown .*Recents hidden' $L && grep -qE 'WINT insets Main caption [0-9]+ nav [1-9]' $L && grep -q 'navigation bar icons' $L"
  chk "+ navigation bar: no Back in a header (the desktop's frame, or our header without Back)" "! grep -q 'header with Back' $L"
  chk "+ navigation bar: a trusted overlay in the window infos (TYPE_NAVIGATION_BAR, InputMonitor.isTrustedOverlay)" "grep -qE 'WINT info NavigationBar of Task=[0-9]+ [0-9]+x[0-9]+ trusted' $L"
  chk "+ navigation bar: a click on Back is KEYCODE_BACK at the activity" "grep -q 'nav: back' $L && grep -q 'INPUT back (nav)' $L && grep -q 'WINT back Main' $L"
  chk "+ navigation bar: a finger on Back too" "grep -q 'INPUT touch down at .* on the navigation bar' $L && [ \$(grep -c 'WINT back Main' $L) -ge 2 ]"
  chk "+ navigation bar: at the bottom edge after a resize (edge drag, where the desktop draws the frame)" "[ \$(grep -c 'WINT back Main' $L) = 3 ]"
  chk "+ navigation bar: Home sends the task back (onStop)" "grep -q 'nav: home' $L && grep -q 'WINT stop Main' $L"
  chk "no crash" "! grep -aqE 'FATAL EXCEPTION|Fatal signal' $L && ! grep -q 'protocol error' $L"
fi
if [ "$WIN_COORDS" != 0 ]; then   # W2d: what an app reads of its places under our header, as AOSP gives them in a freeform task with WMShell's caption
  # (the window is the task, at the display's origin: on screen = in window); Coords is an activity over Main in its task
  for S in back-1 back-1.5 nav-1 system-1; do
    G=$O/gui-coords-$S; L=$G/app.log; D=$G/drive.txt; H=; [ ${S%-*} = back ] && H=color:dce2f9=1.5   # the header's light background
    AHL_SCALE=${S#*-} AHL_APP_CONFIG="bar ${S%-*}" AHL_HWUI_RENDERER=skiagl bash $T/broker/gui.sh $T $G $T/broker/win.apk io.github.jimbambuli.ahl.win 10182 "" "waitlog:WINT resume Main" \
      "clickcolor:cc9900=>WINT resume Coords" "waitlog:WINT coords pixelcopy surface " shot:coords $H "clickcolor:cc6600=>WINT coords touch" > $O/gui-coords-$S.txt 2>&1
    grep "WINT coords" $L | sed "s/^.*WINT coords/$S/" >> $O/coords.txt
    C=$(grep -ohE 'WINT insets Main caption [0-9]+' $L | head -1 | awk '{print $NF}'); N=$(grep -ohE 'WINT insets Main caption [0-9]+ nav [0-9]+' $L | head -1 | awk '{print $NF}'); P=$(grep -oh 'WINT coords dp [0-9]*' $L | awk '{print $NF}')
    px() { awk "BEGIN { printf \"%d\", $1 * $P / 1000 + 0.5 }"; }
    WH=$(grep -oh 'WINT coords decor in window 0,0 on screen 0,0 size [0-9x]*' $L | awk '{print $NF}')
    X=$(px 30); Y=$((C + $(px 20))); SY=$((C + $(px 80))); SW=$(px 100)x$(px 60)
    if [ ${S%-*} = system ]; then chk "from the system: no header, no caption inset" "[ \"$C\" = 0 ]"
    elif [ ${S%-*} = nav ]; then chk "+ navigation bar (the desktop's frame, no header): over the one on top of Main too, the same navigationBars inset" "[ \"$N\" -gt 0 ] && grep -q 'WINT insets Coords caption $C nav $N' $L"
    else chk "the header over the task's activities: over the one on top of Main too, the same captionBar inset" "[ \"$C\" -gt 0 ] && grep -q 'WINT insets Coords caption $C ' $L && grep -q 'WINT coords insets caption Insets{left=0, top=$C, right=0, bottom=0} visible true' $L && grep -q 'PASS $H' $D"; fi
    chk "content below the header: in window and on screen 0,$C" "grep -q 'WINT coords content in window 0,$C on screen 0,$C ' $L"
    chk "a view: getLocationInWindow/OnScreen" "grep -q 'WINT coords block in window $X,$Y on screen $X,$Y size $(px 60)x$(px 40)' $L"
    chk "a press: getRawX/Y - getX/Y = the view's place on screen" "grep -oh 'WINT coords touch .*' $L | head -1 | tr ',' ' ' | awk '{ exit !(\$5 > 0 && \$8 - \$5 == \$13 && \$9 - \$6 == \$14) }'"
    chk "a SurfaceView: place and surface frame" "grep -q 'WINT coords surfaceview in window $X,$SY on screen $X,$SY size $SW frame \[0,0\]\[${SW/x/,}\]' $L"
    chk "window metrics: the window's bounds, the caption inset" "grep -q 'WINT coords metrics current \[0,0\]\[${WH/x/,}\] caption Insets{left=0, top=$C,' $L"
    chk "PixelCopy of the window: the window's size, the view's colour at its place" "grep -q 'WINT coords pixelcopy window 0 $WH block #ffcc6600' $L"
    chk "PixelCopy of the SurfaceView and of its Surface: its colour" "grep -qE 'WINT coords pixelcopy surfaceview 0 $SW centre #ff00(65|66)c[ce]' $L && grep -qE 'WINT coords pixelcopy surface 0 centre #ff00(65|66)c[ce]' $L"
    chk "no crash" "! grep -aqE 'FATAL EXCEPTION|Fatal signal' $L && ! grep -q 'protocol error' $L"
  done
fi
if [ "$WIN_BUTTONS" != 0 ]; then   # 9d: the window buttons in the desktop's order (GNOME button-layout through the Settings portal, a fake one), in our header "with Back"
  S=buttons; G=$O/gui-$S; L=$G/app.log
  printf '%s\n' "org.gnome.desktop.wm.preferences button-layout s close,minimize:maximize" > $O/buttons.ctl
  AHL_GUI_HELPER="env AHL_FAKE_LOOK=$O/buttons.ctl python3 -I $T/broker/portalfake.py $O/none" AHL_APP_CONFIG="bar back" AHL_HWUI_RENDERER=skiagl \
    bash $T/broker/gui.sh $T $G $T/broker/win.apk io.github.jimbambuli.ahl.win 10182 "" "waitlog:WINT resume Main" "fake:at,-30,20,btn,272,1,sleep,40,btn,272,0=>header: maximize" > $O/gui-$S.txt 2>&1
  chk "the desktop's button-layout: close and minimize left of the drag area, maximize right, in that order" "grep -q 'header buttons from the desktop (close,minimize:maximize): left close left minimize right maximize' $L"
  chk "... the rightmost button is maximize then" "grep -q 'header: maximize' $L"
  chk "no crash" "! grep -aqE 'FATAL EXCEPTION|Fatal signal' $L && ! grep -q 'protocol error' $L"
fi
if [ "$WIN_DESK" != 0 ]; then   # W2b: "with Back" in the desktop's style (HeaderLook): KDE's title bar colors and font, GNOME's Adwaita, icons of the icon theme
  S=desk-kde; G=$O/gui-$S; L=$G/app.log
  printf '%s\n' "org.kde.kdeglobals.Colors:Header BackgroundNormal s 222,224,226" "org.kde.kdeglobals.Colors:Header ForegroundNormal s 35,38,41" \
    "org.kde.kdeglobals.Colors:Header][Inactive BackgroundNormal s 239,240,241" "org.kde.kdeglobals.Colors:Header][Inactive ForegroundNormal s 112,125,138" \
    "org.kde.kdeglobals.WM activeFont s Noto Sans,10,-1,5,400,0,0,0,0,0,0,0,0,0,0,1" "org.kde.kdeglobals.Icons Theme s breeze" \
    "org.gnome.desktop.wm.preferences button-layout s icon,close:minimize,maximize" > $O/desk-kde.ctl   # KWin's buttons as GTK has them (kde-gtk-config, the portal's gtk backend)
  AHL_USER_ICONS=$WIN_ICONS AHL_GUI_HELPER="env AHL_FAKE_LOOK=$O/desk-kde.ctl python3 -I $T/broker/portalfake.py $O/none" AHL_APP_CONFIG="bar back" AHL_HWUI_RENDERER=skiagl \
    bash $T/broker/gui.sh $T $G $T/broker/win.apk io.github.jimbambuli.ahl.win 10182 "" "waitlog:WINT resume Main" wait:1 shot:kde "fake:at,12,12,btn,272,1,sleep,40,btn,272,0=>WINT back Main" \
    "fake:at,99.5%,300,sleep,100,btn,272,1,sleep,100,at,115%,300,sleep,200,btn,272,0,sleep,300" > $O/gui-$S.txt 2>&1
  chk "KDE: the title bar's colors of the color scheme (Colors:Header, [Inactive]), the title font, Breeze's icons (librsvg)" "grep -q 'header look kde bg #ffdee0e2 fg #ff232629, inactive #ffeff0f1 #ff232629, font Noto Sans 10.0 ' $G/broker.log && grep -q 'go-previous /.*breeze.*svg window-minimize /.*svg window-maximize /.*svg window-restore /.*svg window-close /.*svg' $G/broker.log"
  chk "KDE: our header in that style, KWin's Breeze height from the font, Back, KWin's button order as GTK has it (button-layout)" "grep -qE 'header in the desktop.s style \(kde\): (2[4-9]|3[0-4]) px high, buttons [0-9]+ px, Back left close right minimize right maximize' $L && grep -q 'header with Back' $L && grep -qE 'WINT insets Main caption (2[4-9]|3[0-4])\b' $L"
  chk "KDE: active colors" "grep -q 'header colors desktop kde, focused background #ffdee0e2 foreground #ff232629' $L"
  chk "KDE: Breeze's window: corners 6 px, its shadow and outline, a band of 8 px to resize from (W2c)" "grep -q 'frame of the desktop.s style: radius 6, band 8, shadows \\[12, 43, 0, 201, ' $L && grep -q 'window with alpha for the round corners (6 px)' $L"
  w0=$(grep -oE 'WIN [0-9]+ configure [1-9][0-9]*x' $L | head -1 | grep -oE '[0-9]+x$'); w1=$(grep -oE 'WIN [0-9]+ configure [1-9][0-9]*x' $L | tail -1 | grep -oE '[0-9]+x$')
  chk "KDE: a drag on the band at the right edge resizes it (KWin: inside the window, 4 px) ($w0 -> $w1)" "[ -n '$w0' ] && [ \${w1%x} -gt \${w0%x} ]"
  chk "KDE: no header button takes the keyboard focus (as KWin's buttons: no focus box on Back)" "! grep -q 'header: focus' $L"
  chk "KDE: a click on Back is KEYCODE_BACK at the activity" "grep -q 'header: back' $L && grep -q 'WINT back Main' $L"
  chk "no crash" "! grep -aqE 'FATAL EXCEPTION|Fatal signal' $L && ! grep -q 'protocol error' $L"
  S=desk-gnome; G=$O/gui-$S; L=$G/app.log
  printf '%s\n' "org.freedesktop.appearance color-scheme u 1" "org.gnome.desktop.interface font-name s Adwaita Sans 11" "org.gnome.desktop.interface icon-theme s Adwaita" \
    "org.gnome.desktop.wm.preferences button-layout s appmenu:minimize,close" > $O/desk-gnome.ctl
  AHL_GUI_HELPER="env AHL_FAKE_LOOK=$O/desk-gnome.ctl python3 -I $T/broker/portalfake.py $O/none" AHL_APP_CONFIG="bar back" AHL_HWUI_RENDERER=skiagl \
    bash $T/broker/gui.sh $T $G $T/broker/win.apk io.github.jimbambuli.ahl.win 10182 "" "waitlog:WINT resume Main" wait:1 shot:gnome "fake:at,-24,23,btn,272,1,sleep,40,btn,272,0=>header: close" > $O/gui-$S.txt 2>&1
  chk "GNOME: libadwaita's header bar (dark: color-scheme 1), the title bold in font-name, Adwaita's icons" "grep -q 'header look gnome bg #ff222226 fg #ffffffff, inactive #ff222226 #80ffffff, font Adwaita Sans 11.0 bold' $G/broker.log && grep -q 'go-previous /.*Adwaita.*svg window-minimize /.*svg window-maximize /.*svg window-restore /.*svg window-close /.*svg' $G/broker.log"
  chk "GNOME: 47 px, Back, button-layout (minimize, close right)" "grep -qE 'header in the desktop.s style \(gnome\): 47 px high, buttons 34 px, Back right minimize right close, title 14.6' $L && grep -qE 'WINT insets Main caption 47\b' $L"
  chk "GNOME: libadwaita's window: corners 15 px, its shadows, a band of 12 px to resize from (W2c)" "grep -q 'frame of the desktop.s style: radius 15, band 12, shadows \\[0, 14, 5, 38, ' $L && grep -q 'window with alpha for the round corners (15 px)' $L"
  chk "GNOME: no header button takes the keyboard focus" "! grep -q 'header: focus' $L"
  chk "GNOME: the rightmost button closes" "grep -q 'header: close' $L && grep -qE 'WINT (destroy|stop) Main' $L"
  chk "no crash" "! grep -aqE 'FATAL EXCEPTION|Fatal signal' $L && ! grep -q 'protocol error' $L"
fi
if [ "$WIN_BACK" != 0 ]; then   # Back without a button (W3): mouse side button, Escape no view takes, Meta+Escape, Meta+Left; horizontal wheel
  S=back; G=$O/gui-$S; L=$G/app.log
  AHL_HWUI_RENDERER=skiagl bash $T/broker/gui.sh $T $G $T/broker/win.apk io.github.jimbambuli.ahl.win 10182 "" "waitlog:WINT resume Main" \
    "fake:btn,275,1,sleep,40,btn,275,0=>WINT back Main" "fake:key,1,1,sleep,40,key,1,0=>INPUT back .escape not taken" \
    "fake:haxis,15,sleep,40,haxis,-15=>WINT scroll h 1.5" \
    "fake:key,125,1,key,1,1,sleep,40,key,1,0,key,125,0" "fake:key,125,1,key,105,1,sleep,40,key,105,0,key,125,0" > $O/gui-$S.txt 2>&1
  chk "mouse side button: KEYCODE_BACK" "grep -q 'PASS fake:btn,275' $G/drive.txt"
  chk "Escape no view takes: Back" "grep -q 'PASS fake:key,1,1' $G/drive.txt"
  chk "horizontal wheel: AXIS_HSCROLL" "grep -q 'PASS fake:haxis' $G/drive.txt"
  chk "Back reaches the activity each time" "[ \$(grep -c 'WINT back Main' $L) -ge 2 ]"
  # Meta+Escape/Meta+Left: KWin keeps both (its own shortcuts; the app sees Meta, not the key): only noted, Back if they come
  for k in ESCAPE DPAD_LEFT; do if grep -q "INPUT back (meta+KEYCODE_$k" $L; then echo "info $S Meta+$k: Back" >> $O/summary.txt
    else echo "info $S Meta+$k: not at the app (the compositor keeps it)" >> $O/summary.txt; fi; done
fi
if [ "$WIN_TOUCH" != 0 ]; then   # fingers (W7, wl_touch): two fingers then cancelled, a tap clicks
  TY=58; grep -qs "decoration server_side" $O/gui-1/app.log && TY=10   # below our own header (W2; none chosen = with Back, A3), unless the desktop draws the frame
  S=touch; G=$O/gui-$S; L=$G/app.log
  AHL_HWUI_RENDERER=skiagl bash $T/broker/gui.sh $T $G $T/broker/win.apk io.github.jimbambuli.ahl.win 10182 "" "waitlog:WINT resume Main" \
    "fake:tdown,0,40,$TY,tframe,sleep,40,tdown,1,80,$TY,tframe,sleep,40,tmove,0,45,$((TY + 2)),tmove,1,85,$((TY + 2)),tframe,sleep,40,tup,1,tframe,sleep,40,tcancel=>WINT touch ACTION_CANCEL" \
    "fake:tdown,0,40,$TY,tframe,sleep,50,tup,0,tframe=>WINT click dialog" > $O/gui-$S.txt 2>&1
  chk "first finger: ACTION_DOWN from a touchscreen device, tool finger" "grep -q 'WINT touch ACTION_DOWN pointers 1 id 0 tool 1 device true' $L"
  chk "second finger: ACTION_POINTER_DOWN, both move in one event" "grep -q 'WINT touch ACTION_POINTER_DOWN(1) pointers 2 id 1' $L && grep -q 'WINT touch ACTION_MOVE pointers 2' $L"
  chk "second finger up: ACTION_POINTER_UP, then cancel" "grep -q 'WINT touch ACTION_POINTER_UP(1) pointers 2 id 1' $L && grep -q 'WINT touch ACTION_CANCEL' $L"
  chk "a tap clicks" "grep -q 'WINT click dialog' $L"
  chk "no crash" "! grep -aqE 'FATAL EXCEPTION|Fatal signal' $L && ! grep -q 'protocol error' $L"
fi
if [ "$WIN_CAPTURE" != 0 ]; then   # pointer capture (W8): asked for by a click, relative motion, the right button gives it back
  S=capture; G=$O/gui-$S; L=$G/app.log
  AHL_HWUI_RENDERER=skiagl bash $T/broker/gui.sh $T $G $T/broker/win.apk io.github.jimbambuli.ahl.win 10182 "" "waitlog:WINT resume Main" \
    "clickcolor:336699=>WINT capture true" "fake:rel,7,3,sleep,40,rel,-2,5=>WINT captured ACTION_MOVE dx -2.0" \
    "fake:btn,273,1,sleep,40,btn,273,0=>WINT capture false" "clickcolor:aa0000=>WINT click dialog" > $O/gui-$S.txt 2>&1
  chk "capture on: the desktop locked the pointer, the app hears it" "grep -q 'INPUT pointer capture on' $L && grep -q 'WINT capture true' $L"
  chk "relative motion: the deltas, SOURCE_MOUSE_RELATIVE" "grep -q 'WINT captured ACTION_MOVE dx 7.0 dy 3.0 rel 7.0 relative true' $L"
  chk "a button while captured, then given back" "grep -q 'WINT captured ACTION_BUTTON_PRESS' $L && grep -q 'WINT capture false' $L"
  chk "the pointer as before: a click" "grep -q 'WINT click dialog' $L"
  chk "no crash" "! grep -aqE 'FATAL EXCEPTION|Fatal signal' $L && ! grep -q 'protocol error' $L"
fi
if [ "$WIN_OUTPUTS" != 0 ]; then   # two outputs (W9): the one display takes the values of the output the window is on (wl_surface.enter)
  S=outputs; G=$O/gui-$S; L=$G/app.log
  AHL_OUTPUT2="1920x1080@50000 2" AHL_HWUI_RENDERER=skiagl bash $T/broker/gui.sh $T $G $T/broker/win.apk io.github.jimbambuli.ahl.win 10182 "" "waitlog:WINT resume Main" \
    "output:2=>WINT display changed [0-9]+x[0-9]+ [0-9]+ Hz dpi 320" wait:3 "output:1=>WINT display changed 1280x800 [0-9]+ Hz dpi 160" wait:3 > $O/gui-$S.txt 2>&1
  m=$(grep -A12 'Virtual-1' $G/kscreen-2.log | grep -oE '[0-9]+x[0-9]+@[0-9.]+\*' | head -1); hz=${m#*@}; hz=$(awk "BEGIN{printf \"%d\", ${hz%\*} + 0.5}"); m=${m%@*}
  [ "$m" = 1920x1080 ] || echo "info outputs the second output kept $m (kscreen-doctor without custom modes)" >> $O/summary.txt
  chk "the desktop has two outputs (the second $m, $hz Hz, scale 2)" "[ -n '$m' ] && grep -A12 'Virtual-1' $G/kscreen-2.log | grep -q 'Scale: 2'"
  chk "at the start: the display of the first output (1280x800, density 160)" "grep -qE 'WINT display 1280x800 [0-9]+ Hz dpi 160' $L && grep -q 'create Main density 160' $L"
  chk "on the second output: the display changes to its mode, refresh rate and scale" "grep -q 'WINT display changed $m $hz Hz dpi 320' $L"
  chk "... the task's density follows its scale (preferred_scale): density 320" "grep -q 'create Main density 320' $L"
  chk "... the broker's view (proxy) follows too" "grep -q 'wlfocus: uid [0-9]* output $m scale 2' $G/broker.log"
  chk "back on the first output: its display again" "grep -qE 'WINT display changed 1280x800 [0-9]+ Hz dpi 160' $L"
  chk "no crash" "! grep -aqE 'FATAL EXCEPTION|Fatal signal' $L && ! grep -q 'protocol error' $L"
fi
if [ "$WIN_CLEAR" != 0 ]; then   # CLEAR_TOP, CLEAR_TASK (W11): Main -> StepB -> StepC, StepC -> StepB with CLEAR_TOP, StepB -> Main with CLEAR_TOP|SINGLE_TOP, Main -> Main with NEW_TASK|CLEAR_TASK
  S=clear; G=$O/gui-$S; L=$G/app.log
  AHL_HWUI_RENDERER=skiagl bash $T/broker/gui.sh $T $G $T/broker/win.apk io.github.jimbambuli.ahl.win 10182 "" "waitlog:WINT resume Main" \
    "clickcolor:6633cc=>WINT click clear" "waitlog:WINT start Main clearing the task" wait:4 > $O/gui-$S.txt 2>&1
  n() { grep -c "WINT $1" $L; }
  chk "CLEAR_TOP: the one over the target (StepC) finishes" "[ \$(n 'destroy StepC') = 1 ]"
  chk "... the target, standard without SINGLE_TOP, finishes and starts anew" "awk '/WINT destroy StepB/ && !d { d = NR } /WINT create StepB/ { if (++c == 2) s = NR } END { exit !(d && s && d < s) }' $L && ! grep -q 'WINT new intent StepB' $L"
  chk "CLEAR_TOP|SINGLE_TOP: the one over Main finishes, Main gets the intent" "[ \$(grep -c 'WINT destroy StepB' $L) = 2 ] && grep -q 'WINT new intent Main task' $L && [ \$(grep -c 'WINT create Main' $L) -ge 1 ]"
  chk "NEW_TASK|CLEAR_TASK: the task's Main finishes, a new Main is its root" "[ \$(n 'destroy Main') = 1 ] && [ \$(grep -c 'WINT create Main' $L) = 2 ]"
  chk "no crash" "! grep -aqE 'FATAL EXCEPTION|Fatal signal' $L && ! grep -q 'protocol error' $L"
fi
if [ "$WIN_CLIENT" != 0 ]; then   # what an activity asks of its activity client controller (W1): caller, immersive, initial caller, sub activity, fullscreen, up, Back of a task root, finishAffinity
  S=client; G=$O/gui-$S; L=$G/app.log
  AHL_HWUI_RENDERER=skiagl bash $T/broker/gui.sh $T $G $T/broker/win.apk io.github.jimbambuli.ahl.win 10182 "" "waitlog:WINT resume Main" \
    "clickcolor:5599dd=>WINT click client" "waitlog:WINT client finishAffinity" wait:3 > $O/gui-$S.txt 2>&1
  n() { grep -c "WINT $1\$" $L; }
  chk "getCallingActivity: the activity the result goes to" "grep -q 'WINT client calling activity .Main' $L"
  chk "isImmersive from the manifest, then as set" "grep -q 'WINT client immersive false then true' $L"
  chk "getInitialCaller: the own uid and package (ACCESS_SHARED_IDENTITY)" "grep -q 'WINT client initial caller uid own package io.github.jimbambuli.ahl.win' $L"
  chk "shouldUpRecreateTask: same affinity, no" "grep -q 'WINT client up recreates task false' $L"
  chk "no cross-window blur, HDR/SDR ratio 1, the lock screen left only while disabled, no recording of its windows (WINDOW_STATE_NOT_VISIBLE 0)" "grep -q 'WINT client cross-window blur false' $L && grep -q 'WINT client hdr/sdr ratio 1.0' $L && grep -q 'WINT client keyguard exit not disabled false' $L && grep -q 'WINT client keyguard exit disabled true' $L && grep -q 'WINT client screen recording 0' $L"
  chk "settings behind the services, their defaults: spell checker on, no accessibility timeout (the app's own 5000), no monkey" "grep -q 'WINT client spell checker true a11y timeout 5000 monkey false' $L"
  chk "isBackgroundRestricted: RUN_ANY_IN_BACKGROUND allowed by default" "grep -q 'WINT client background restricted false' $L"
  chk "getRecentTasks: its own task, newest first" "grep -qE 'WINT client recent tasks [1-9][0-9]* first .Main' $L"
  chk "setLocusContext of its own activity; the intent of a PendingIntent only with GET_INTENT_SENDER_INTENT" "grep -q 'WINT client locus set' $L && grep -q 'WINT client intent of pending intent SecurityException' $L"
  chk "stylus handwriting without an Android input method: delegation false, connectionless unsupported (error 1)" "grep -q 'WINT client handwriting delegation false' $L && grep -q 'WINT client connectionless handwriting error 1' $L"
  chk "registerScreenCaptureCallback: kept by the broker" "grep -q 'WINT client screen capture callback registered' $L && ! grep -q 'UNIMPLEMENTED IActivityTaskManager' $G/broker.log && ! grep -q 'UNIMPLEMENTED window' $L"
  chk "finishActivity(requestCode): the sub activity finishes, its result comes" "[ \$(n 'destroy UpSub') = 1 ] && grep -q 'WINT client result 9 0' $L"
  chk "releaseInstance of the covered Up: destroyed, launched anew when uncovered, then the result" "grep -q 'WINT client release true' $L && awk '/WINT create Up density/ { c++ } c == 2 && /WINT client result 9 0/ { ok = 1 } END { exit !(ok && c == 2) }' $L"
  chk "requestFullscreenMode: enter and exit approved, the window takes the screen" "grep -q 'WINT client fullscreen enter ok' $L && grep -q 'WINT client fullscreen exit ok' $L && grep -qE 'WIN [0-9]+ fullscreen \(requestFullscreenMode\)' $L"
  chk "... no longer multi-window in fullscreen, again after" "awk '/WINT client fullscreen enter ok/ { e = 1 } e && /WINT client multi-window false/ { f = 1 } f && /WINT client fullscreen exit ok/ { x = 1 } x && /WINT client multi-window true/ { ok = 1 } END { exit !ok }' $L"
  chk "navigateUpTo: Up finishes, Main is started anew and the old one finishes" "grep -q 'WINT client navigate up true' $L && [ \$(n 'destroy Up') = 2 ] && grep -q 'navigate-up: .*Up finishes' $G/broker.log && grep -q 'navigate-top: .*Main finishes' $G/broker.log"
  chk "Back of a task root: it finishes (no home launched it)" "grep -q 'WINT client back Root' $L && grep -q 'broker: activityDestroyed' $G/broker.log && awk '/WINT client back Root/ { b = 1 } b && /WINT destroy Root\$/ { ok = 1 } END { exit !ok }' $L"
  chk "finishAffinity: RootB and Root under it finish" "[ \$(n 'destroy RootB') = 1 ] && [ \$(n 'destroy Root') = 2 ] && grep -q 'request-affinity: .*Root finishes' $G/broker.log"
  chk "nothing of the controller unimplemented, no crash" "! grep -q 'UNIMPLEMENTED IActivityClientController' $G/broker.log && ! grep -aqE 'FATAL EXCEPTION|Fatal signal' $L"
fi
if [ "$WIN_WIDGET" != 0 ]; then   # app widgets (W3): the test app hosts its own widget as a launcher does; binding granted by the shell as CTS does
  S=widget; G=$O/gui-$S; L=$G/app.log
  { echo "for i in \$(seq 300); do grep -q 'WINT widget bind allowed false' \$2 && break; sleep 0.2; done"
    echo "env -u WAYLAND_DISPLAY bash $T/broker/box.sh am cmd appwidget grantbind --package io.github.jimbambuli.ahl.win --user 0"
    echo "for i in \$(seq 300); do grep -q 'WINT widget ids after delete' \$2 && break; sleep 0.2; done"; } > $O/widget.sh
  AHL_AM_STEPS=widget AHL_GUI_DRIVE="bash $O/widget.sh" AHL_HWUI_RENDERER=skiagl bash $T/broker/gui.sh $T $G $T/broker/win.apk io.github.jimbambuli.ahl.win 10182 "" "waitlog:WINT widget bind allowed" > $O/gui-$S.txt 2>&1
  chk "FEATURE_APP_WIDGETS, the app's provider listed with its size and configuration activity" "grep -q 'WINT widget feature true provider 120x60 configure true' $L"
  chk "an app without BIND_APPWIDGET may not bind; after the shell's grantbind it may" "grep -q 'WINT widget bind allowed false' $L && grep -q 'WINT widget bound ids 1 host ids 1' $L"
  chk "the provider enabled and updated, its configuration activity ran with the id, the result came to the host" "grep -q 'WINT widget enabled' $L && grep -qE 'WINT widget update [0-9]+' $L && grep -qE 'WINT widget configure [1-9]' $L && grep -q 'WINT widget configured true' $L"
  chk "... updated again once the configuration ended (the system's configuration proxy: setConfigActivityComplete)" "awk '/WINT widget configure [0-9]/ { c = 1 } c && /WINT widget update [0-9]+/ { ok = 1 } END { exit !ok }' $L"
  chk "the host shows the provider's views; a size it reports reaches the provider (200x100 dp less the host view's default padding)" "grep -qE 'WINT widget shows widget [0-9]+\$' $L && grep -q 'WINT widget options 184x84' $L"
  chk "a click on the widget: the provider's PendingIntent, its new views in the host" "grep -qE 'WINT widget clicked [0-9]+' $L && grep -q 'WINT widget shows clicked after click' $L"
  chk "deleted: the provider hears it, no widget left" "grep -q 'WINT widget deleted 1' $L && grep -q 'WINT widget disabled' $L && grep -q 'WINT widget ids after delete 0' $L"
  chk "nothing of the service unimplemented, no crash" "! grep -q 'UNIMPLEMENTED' $G/broker.log && ! grep -aqE 'FATAL EXCEPTION|Fatal signal' $L"
fi
if [ "$WIN_TRANSLUCENT" != 0 ]; then   # rests of W1a (W14): setTranslucent at run time, a dialog's window info, translucent over a maximized window
  S=translucent; G=$O/gui-$S; L=$G/app.log; D=$G/drive.txt
  AHL_HWUI_RENDERER=skiagl bash $T/broker/gui.sh $T $G $T/broker/win.apk io.github.jimbambuli.ahl.win 10182 "" "waitlog:WINT resume Main" \
    "clickcolor:66ccaa=>WINT click watch" "waitlog:as xdg_popup" "clickcolor:ccaa66=>WINT click in watch" "clickcolor:aa0000=>WINT click dialog" wait:1 "clickcolor:ff8800=>WINT click in dialog" \
    maximize:1 wait:2 "clickcolor:aa00aa=>WINT click over" wait:2 shot:over "clickcolor:663300=>WINT click end over" maximize:0 wait:2 \
    "clickcolor:339966=>WINT click glass" wait:2 "clickcolor:00ccff=>WINT click glass dialog" "waitlog:WINT info" "clickcolor:ff8800=>WINT click in dialog" \
    "clickcolor:cc3399=>WINT new intent Glass" wait:1 "clickcolor:9933cc=>WINT click glass icon" wait:1 \
    color:3366cc=0 "clickcolor:99cc00=>WINT translucent" wait:2 color:3366cc=0 shot:glass "clickcolor:00ccff=>WINT click glass dialog" wait:1 "clickcolor:ff8800=>WINT click in dialog" \
    "clickcolor:006633=>WINT opaque" "clickcolor:663366=>WINT click end glass" wait:1 "clickcolor:aa0000=>WINT click dialog" > $O/gui-$S.txt 2>&1
  chk "setTranslucent(true) of an opaque activity: true, again false (no change)" "grep -q 'WINT translucent true again false' $L"
  chk "... its window, a layer in the toplevel of the one below in its task from its start (as Android: one task, one window), lets it show" "grep -qE 'WIN [0-9]+\\(layer type=1 io.github.jimbambuli.ahl.win/io.github.jimbambuli.ahl.win.Glass\\) as wl_subsurface' $L && grep -qE 'WIN task [0-9]+ translucent \\(setTranslucent\\) in the toplevel [0-9]+ of the activity below' $L"
  chk "... which shows through (more of the one below's ground on the screen than before)" "awk '/^color 3366cc/ { p[++n] = \$3 } END { exit !(n == 2 && p[2] > p[1] + 3) }' $D"
  chk "... a dialog of it takes the click" "[ \$(grep -c 'WINT click in dialog' $L) = 3 ]"
  chk "window infos (WindowInfosListener): the dialog's frame without its shadow (surface insets)" "awk '/WINT dialog frame/ { f = \$NF } /WINT info / && f && \$NF == f { m = 1 } END { exit !m }' $L"
  chk "setTranslucent(false) again: true" "grep -q 'WINT opaque true' $L"
  chk "a popup that is not focusable and watches outside touches: a click in it stays, a mouse click next to it gives ACTION_OUTSIDE (dismissed)" "grep -q 'WINT click in watch' $L && grep -q 'WINT watch dismissed' $L"
  chk "an activity of a process that ran already (no pid of its own start): SINGLE_TOP brings its window to the front" "grep -q 'WINT new intent Glass' $L && grep -q 'broker: startActivity .*Glass.* is on top, new intent' $G/broker.log && grep -qE 'WIN [0-9]+ to the front' $L"
  chk "... setTaskDescription gives its task's window (the toplevel it is in) the icon" "grep -qE 'WIN [0-9]+ icon [0-9]+x[0-9]+ from the task description' $L"
  if grep -qE 'configure [0-9]+x[0-9]+ states=[0-9]*[13579] ' $L; then
    chk "translucent over a maximized window: no relaunch (it starts in that task's bounds)" "grep -q 'WINT create Over' $L && ! grep -qE 'WIN [0-9]+ relaunch io.github.jimbambuli.ahl.win.Over' $L && grep -q 'WINT click end over' $L"
  else echo "info $S maximized: not checked (the desktop did not maximize the window)" >> $O/summary.txt; fi
  chk "no crash" "! grep -aqE 'FATAL EXCEPTION|Fatal signal' $L && ! grep -q 'protocol error' $L"
fi
if [ "$WIN_ICON" != 0 ]; then   # the window's icon (W6, xdg-toplevel-icon): the activity's, then the task description's
  S=icon; G=$O/gui-$S; L=$G/app.log
  AHL_HWUI_RENDERER=skiagl bash $T/broker/gui.sh $T $G $T/broker/win.apk io.github.jimbambuli.ahl.win 10182 "" "waitlog:WINT resume Main" \
    "waitlog:WIN [0-9]+ icon [0-9]+x[0-9]+ from the activity" "clickcolor:996633=>WINT task icon" "waitlog:WIN [0-9]+ icon [0-9]+x[0-9]+ from the task description" \
    "clickcolor:aa0000=>WINT click dialog" > $O/gui-$S.txt 2>&1
  chk "the desktop takes window icons, the first is the activity's" "grep -qE 'WIN [0-9]+ icon [0-9]+x[0-9]+ from the activity' $L"
  chk "setTaskDescription through the broker: the task description's icon" "grep -qE 'WIN [0-9]+ icon [0-9]+x[0-9]+ from the task description' $L"
  chk "takes clicks afterwards" "grep -q 'WINT click dialog' $L"
  chk "no crash" "! grep -aqE 'FATAL EXCEPTION|Fatal signal' $L && ! grep -q 'protocol error' $L"
fi
if [ "$WIN_LOOK" != 0 ]; then   # the desktop's look (W5a) through the Settings portal (a fake one): dark, contrast, text size; changed at run time
  S=look; G=$O/gui-$S; L=$G/app.log
  printf '%s\n' "org.freedesktop.appearance color-scheme u 1" "org.freedesktop.appearance contrast u 1" "org.freedesktop.appearance accent-color (ddd) 1.0 0.5 0.0" "org.kde.kdeglobals.General font s Noto Sans,12.5,-1,5,400,0,0,0,0,0,0,0,0,0,0,1" > $O/look.ctl
  printf '%s\n' "org.freedesktop.appearance color-scheme u 2" "org.freedesktop.appearance contrast u 0" "org.freedesktop.appearance accent-color (ddd) 0.1 0.7 0.2" "org.kde.kdeglobals.General font s Noto Sans,12.5,-1,5,400,0,0,0,0,0,0,0,0,0,0,1" "org.gnome.desktop.interface text-scaling-factor d 1.5" > $O/look2.ctl
  AHL_GUI_HELPER="env AHL_FAKE_LOOK=$O/look.ctl python3 -I $T/broker/portalfake.py $O/none" AHL_GUI_DRIVE="sh -c 'mv $O/look2.ctl $O/look.ctl; sleep 6'" \
    AHL_HWUI_RENDERER=skiagl bash $T/broker/gui.sh $T $G $T/broker/win.apk io.github.jimbambuli.ahl.win 10182 "" "waitlog:WINT resume Main" > $O/gui-$S.txt 2>&1
  chk "at the start: dark, contrast 1, text size of the KDE font (12.5 pt: 1.25)" "grep -q 'WINT look Main night true fontScale 1.25 contrast 1.0' $L"
  chk "a change reaches the process (ConfigurationChangeItem), GNOME's text-scaling-factor first" "grep -q 'WINT app config night false fontScale 1.5' $L"
  chk "the contrast change reaches UiModeManager's listeners" "grep -q 'WINT contrast changed 0.0' $L"
  chk "the activity is relaunched for night mode and text size" "grep -qE 'WIN [0-9]+ relaunch io.github.jimbambuli.ahl.win.Main: .*UI_MODE' $L && grep -qE 'WIN [0-9]+ relaunch io.github.jimbambuli.ahl.win.Main: .*FONT_SCALE' $L"
  chk "and has them then" "grep -q 'WINT look Main night false fontScale 1.5 contrast 0.0' $L"
  # Dynamic Color (W5b): the accent color as seed of the framework's palette (orange #ff8000: hue 30; then green #1ab333: hue 128)
  hue() { grep -o "WINT colors Main .* hue [0-9]*" $L | sed -n "$1p" | awk '{print $NF}'; }
  chk "at the start: the system palette from the accent color (orange; hue of accent1 500: $(hue 1))" "h=\$(hue 1); [ -n \"\$h\" ] && [ \$h -ge 10 ] && [ \$h -le 50 ]"
  chk "the new accent color gives new overlays to the process and a relaunch for the assets" "grep -qE 'WIN [0-9]+ relaunch io.github.jimbambuli.ahl.win.Main: .*ASSETS_PATHS' $L"
  chk "and has the new palette then (green; hue: $(hue '$'))" "h=\$(hue '\$'); [ -n \"\$h\" ] && [ \$h -ge 98 ] && [ \$h -le 158 ]"
  chk "no crash" "! grep -aqE 'FATAL EXCEPTION|Fatal signal' $L && ! grep -q 'protocol error' $L"
fi
if [ "$WIN_DND" != 0 ]; then   # drag and drop from the desktop (W10): text from another client (testdnd, a drag source) dropped on the window
  S=dnd; G=$O/gui-$S; L=$G/app.log
  AHL_GUI_HELPER="$T/own/bin/testdnd dropped-text-W10" AHL_HWUI_RENDERER=skiagl bash $T/broker/gui.sh $T $G $T/broker/win.apk io.github.jimbambuli.ahl.win 10182 "" \
    "waitlog:WINT resume Main" wait:1 "dragin:testdnd,50%,60=>WINT drag ended Main" wait:1 "clickcolor:aa0000=>WINT click dialog" "clickcolor:ff8800=>WINT click in dialog" \
    "dragcolor:447799,00aa00=>WINT drag ended Main result true" wait:1 "clickcolor:aa0000=>WINT click dialog" \
    "clickcolor:ff8800=>WINT click in dialog" wait:1 "dragcolor:cc3366,7f3f1f=>DND our drag taken" wait:1 "dragcolor:6699ff,00aa00=>WINT drag ended Main result false" wait:1 \
    "tdragcolor:447799,00aa00=>WINT drag ended Main result true" wait:1 > $O/gui-$S.txt 2>&1
  chk "a drag from another client: the window hears ACTION_DRAG_STARTED (text/plain) once, also over our header, its view ENTERED" "awk '/WINT drag started Main text\/plain/ { n++ } /WINT drag ended Main/ { exit } END { exit n != 1 }' $L && grep -q 'WINT drag entered Main' $L"
  chk "... the drop brings its text (ClipData), the window takes it (reportDropResult)" "grep -q 'WINT drop Main text dropped-text-W10' $L && grep -q 'DND drop taken' $L"
  chk "... ACTION_DRAG_ENDED with result true; the source hears the drop finished" "grep -q 'WINT drag ended Main result true' $L && grep -q 'testdnd .* finished' $G/helper.log"
  chk "a drag from the app within its window (startDragAndDrop -> performDrag, a Wayland drag of ours): started, the press cancelled" "grep -q 'WINT drag start true' $L && grep -q 'WINT carry cancel' $L"
  chk "... dropped on the window: its own ClipData, ACTION_DRAG_ENDED result true" "grep -q 'WINT drop Main text carried' $L && [ \$(grep -c 'WINT drag ended Main result true' $L) -ge 2 ]"
  chk "takes clicks afterwards" "[ \$(grep -c 'WINT click dialog' $L) = 2 ]"
  chk "View.cancelDragAndDrop (cancelDragAndDrop): the drag ends, ACTION_DRAG_ENDED result false, no drop" "grep -q 'WINT cancel drag' $L && grep -q 'DND our drag cancelled by the app' $L && grep -q 'WINT drag ended Main result false' $L && ! grep -q 'WINT drop Main text dropped$' $L"
  chk "a global drag from the app (DRAG_FLAG_GLOBAL) onto another client: it gets the text, the app ACTION_DRAG_ENDED result true" "grep -q 'testdnd .* received flung-W10' $G/helper.log && grep -q 'DND our drag taken' $L && [ \$(grep -c 'WINT drag ended Main result true' $L) = 4 ]"
  chk "a drag with a finger: started, the finger's gesture cancelled (as InputDispatcher transfers the touch), dropped" "grep -q 'WINT drag start true tool 1' $L && [ \$(grep -c 'WINT carry cancel' $L) = 2 ] && [ \$(grep -c 'WINT drop Main text carried' $L) = 2 ]"
  I=$(grep -oP 'DND drag icon \K[0-9]+' $L | head -1)
  chk "the drag shadow is the drag's icon (start_drag with the shadow's surface, the composer shows its buffer there)" "[ -n '$I' ] && grep -q 'icon $I at' $G/app.log && grep -q 'WIN $I buffer' $L"
  chk "no crash" "! grep -aqE 'FATAL EXCEPTION|Fatal signal' $L && ! grep -q 'protocol error' $L"
  # files (15b): a file manager's drag of two files, one in the desktop's Download (the broker's sandbox has it), one not
  S=dndf; G=$O/gui-$S; L=$G/app.log; X=$G/files; mkdir -p $X/Downloads
  echo file-content-W10 > $X/Downloads/dropped-W10.txt; echo secret-W10 > $X/secret-W10.txt; printf 'XDG_DOWNLOAD_DIR="%s"\n' $X/Downloads > $X/user-dirs.dirs
  AHL_SYSAPPS=1 AHL_USER_DIRS=$X/user-dirs.dirs AHL_GUI_HELPER="$T/own/bin/testdnd file://$X/Downloads/dropped-W10.txt file://$X/secret-W10.txt" AHL_HWUI_RENDERER=skiagl \
    bash $T/broker/gui.sh $T $G $T/broker/win.apk io.github.jimbambuli.ahl.win 10182 "" "waitlog:WINT resume Main" wait:1 "dragin:testdnd,50%,60=>WINT drag ended Main" wait:1 > $O/gui-$S.txt 2>&1
  chk "files from another client (15b): ACTION_DRAG_STARTED as text/uri-list; the broker read the offer along" "grep -q 'WINT drag started Main text/uri-list' $L && grep -q 'took a drop as text/uri-list' $G/broker.log"
  chk "... only the file the broker can open is given (1 of 2), a content URI (the drag's description stays text/uri-list, ViewRootImpl), not readable before take" "grep -q 'drop for io.github.jimbambuli.ahl.win: 1 of 2 file' $G/broker.log && grep -q 'WINT drop Main file text/uri-list before take' $L && ! grep -q 'before take file-content' $L"
  chk "... readable after requestDragAndDropPermissions; the drop taken, the source hears it finished" "grep -q 'WINT drop Main file permissions true read file-content-W10' $L && grep -q 'DND drop taken' $L && grep -q 'testdnd .* finished' $G/helper.log"
  chk "no crash" "! grep -aqE 'FATAL EXCEPTION|Fatal signal' $L && ! grep -q 'protocol error' $L"
  # files through the FileTransfer portal (as Dolphin/Nautilus offer them to a sandbox): the test session's document portal
  S=dndft; G=$O/gui-$S; L=$G/app.log; X=$G/files; mkdir -p $X/Downloads
  echo file-content-W10 > $X/Downloads/dropped-W10.txt; echo secret-W10 > $X/secret-W10.txt; printf 'XDG_DOWNLOAD_DIR="%s"\n' $X/Downloads > $X/user-dirs.dirs
  AHL_SYSAPPS=1 AHL_USER_DIRS=$X/user-dirs.dirs AHL_GUI_HELPER="bash $T/broker/dndportal.sh $G/portal $T/own/bin/testdnd --ft file://$X/Downloads/dropped-W10.txt file://$X/secret-W10.txt" AHL_HWUI_RENDERER=skiagl \
    bash $T/broker/gui.sh $T $G $T/broker/win.apk io.github.jimbambuli.ahl.win 10182 "" "waitlog:WINT resume Main" wait:1 "dragin:testdnd,50%,60=>WINT drag ended Main" wait:1 > $O/gui-$S.txt 2>&1
  chk "files as a FileTransfer key (15b): the app takes the key before the paths; the broker read it along and asked the portal" "grep -q 'testdnd .* filetransfer key' $G/helper.log && grep -q 'took a drop as application/vnd.portal.filetransfer' $G/broker.log && grep -qE 'drop for io.github.jimbambuli.ahl.win: [12] of 2 file.* from application/vnd.portal.filetransfer' $G/broker.log"
  chk "... the app reads the file after take; the source hears it finished" "grep -q 'WINT drop Main file permissions true read file-content-W10' $L && grep -q 'testdnd .* finished' $G/helper.log"
  grep -oE 'drop for io.github.jimbambuli.ahl.win: [0-9]+ of 2' $G/broker.log | sed 's/^/info dndft /' >> $O/summary.txt
  chk "no crash" "! grep -aqE 'FATAL EXCEPTION|Fatal signal' $L && ! grep -q 'protocol error' $L"
fi
if [ "$WIN_A11Y" != 0 ]; then   # accessibility (W13): a test's UiAutomation (`am instrument`, Nodes) queries Main's window's nodes
  S=a11y; G=$O/gui-$S; L=$G/app.log
  echo "env -u WAYLAND_DISPLAY bash $T/broker/box.sh am cmd instrument io.github.jimbambuli.ahl.win/io.github.jimbambuli.ahl.win.Nodes" > $O/a11y.sh
  AHL_GUI_DRIVE="bash $O/a11y.sh" AHL_HWUI_RENDERER=skiagl bash $T/broker/gui.sh $T $G $T/broker/win.apk io.github.jimbambuli.ahl.win 10182 "" "waitlog:WINT resume Main" > $O/gui-$S.txt 2>&1
  R=$G/drive-extra.txt
  chk "the active window: Main's, not our header's (getRootInActiveWindow); its nodes by id down to the blocks" "grep -qE 'root=io.github.jimbambuli.ahl.win children [1-9]' $R && grep -q 'child=android.widget' $R && grep -q 'walk=.*dialog' $R && ! grep -q 'walk=.*Minimize' $R"
  chk "a node by its text, its click action reaches the view" "grep -q 'found=1' $R && grep -q 'click=true' $R && grep -q 'WINT click dialog' $L"
  chk "the header's buttons described with the app's name (AppHeaderViewHolder.populateA11yStrings)" "grep -q 'header=.*Minimize Window test' $R && grep -q 'header=.*Close Window test' $R && grep -qE 'header=.*(Maximize|Restore) Window test' $R && ! grep -q 'header=.*%1' $R"
  chk "no crash" "! grep -aqE 'FATAL EXCEPTION|Fatal signal' $L && ! grep -q 'protocol error' $L"
fi
if [ "$WIN_KEYS" != 0 ]; then   # the desktop's keyboard layout (Swiss German, then US after Meta+Alt+K) in a text field: one character per key
  S=keys; G=$O/gui-$S; L=$G/app.log
  k() { for c in "$@"; do printf 'key,%s,1,sleep,20,key,%s,0,sleep,40,' $c $c; done; }
  m() { printf 'key,%s,1,sleep,20,' $1; k $2; printf 'key,%s,0,sleep,40,' $1; }   # modifier held around one key
  # ch: Shift+A, the keys of y and z (evdev Z, Y), space, ä (apostrophe key), AltGr+2 = @, dead ^ then e = ê
  CH="$(m 42 30)$(k 44 21 57 40)$(m 100 3)$(k 13 18)sleep,200"
  SW="key,125,1,sleep,20,key,56,1,sleep,20,key,37,1,sleep,20,key,37,0,sleep,20,key,56,0,sleep,20,key,125,0,sleep,300"
  # the desktop's keyboards and pointers: the broker's reader leaves them alone (the user may read them: group input)
  IN=""; for e in /dev/input/event*; do [ -r $e ] && IN=/dev/input && break; done
  AHL_INPUT=$IN AHL_XKB=ch,us AHL_HWUI_RENDERER=skiagl bash $T/broker/gui.sh $T $G $T/broker/hello.apk io.github.jimbambuli.ahl.hello 10123 "" \
    "click:Type here" "fake:$CH" wait:1 "fake:$SW=>wlwin: xkb layout 1" "fake:$(k 44 21)sleep,200" wait:1 > $O/gui-$S.txt 2>&1
  chk "the desktop's layout: Swiss German keymap" "grep -q 'xkb keymap .* layout 0 \"German (Switzerland)\"' $L"
  chk "one character per key in the layout (y z, space, ä, AltGr @, dead key ê, capital)" "grep -q 'HELLO text \"Ayz ä@ê\"' $L"
  chk "layout switched on the desktop: the next key in US" "grep -q 'wlwin: xkb layout 1 ' $L && grep -q 'HELLO text \"Ayz ä@êzy\"' $L"
  chk "nothing else typed" "[ \"\$(grep -o 'HELLO text .*' $L | tail -1)\" = 'HELLO text \"Ayz ä@êzy\"' ]"
  # (not even opened: sorted by sysfs; the reader opened no keyboard, pointer or touch device, EventHub logs each it opens;
  # a game controller is the reader's, EventHub gives it KEYBOARD for its buttons as on Android)
  if [ -n "$IN" ]; then chk "the desktop's keyboards are not the broker's" "grep -q \"the desktop's keyboard, not opened\" $G/broker.log && ! grep -E 'EventHub: New device: .*classes=[^,]*(KEYBOARD|CURSOR|TOUCH)' $G/broker.log | grep -qv 'classes=[^,]*GAMEPAD' && ! grep -q 'input: no focused app.*KeyEvent.*source=0x101' $G/broker.log"
  else echo "info $S the broker's reader: no readable /dev/input here, not checked" >> $O/summary.txt; fi
  chk "no crash" "! grep -aqE 'FATAL EXCEPTION|Fatal signal' $L && ! grep -q 'protocol error' $L"
fi
SPI=${WIN_ATSPI_LAUNCHER:-}   # (env: a launcher outside the system's paths, with at-spi2-registryd next to it)
[ -n "$SPI" ] || SPI=$(ls /usr/libexec/at-spi-bus-launcher /usr/lib/at-spi2-core/at-spi-bus-launcher /usr/libexec/at-spi2/at-spi-bus-launcher 2>/dev/null | head -1)
if [ "$WIN_ATSPI" != 0 ] && [ -z "$SPI" ]; then echo "info atspi not checked: no at-spi-bus-launcher on this machine" >> $O/summary.txt
elif [ "$WIN_ATSPI" != 0 ]; then   # AT-SPI (W13 b): an assistive technology on the test's own AT-SPI bus (atspidrive.py, libatspi)
  S=atspi; G=$O/gui-$S; L=$G/app.log
  echo "exec bash $T/broker/atspibus.sh $SPI" > $O/atspi-bus.sh
  echo "python3 -I $T/broker/atspidrive.py" > $O/atspi.sh
  AHL_GUI_HELPER="bash $O/atspi-bus.sh" AHL_GUI_DRIVE="bash $O/atspi.sh" AHL_HWUI_RENDERER=skiagl bash $T/broker/gui.sh $T $G $T/broker/win.apk io.github.jimbambuli.ahl.win 10182 "" "waitlog:WINT resume Main" > $O/gui-$S.txt 2>&1
  R=$G/drive-extra.txt
  chk "an assistive technology listens: accessibility on" "grep -q 'atspi: an assistive technology listens' $G/broker.log"
  chk "the app on the AT-SPI desktop (Socket.Embed), its frame, the nodes by name" "grep -q 'app=Window test' $R && grep -q 'toolkit=Android role application' $R && grep -q 'frames=Window test/frame' $R && grep -q 'names=.*dialog' $R"
  chk "a node: role, actions, extents in the window, its click reaches the view" "grep -qE 'found=dialog role .*button' $R && grep -q 'actions=.*click' $R && grep -qE 'extents=[0-9]+,[0-9]+ [1-9][0-9]*x[1-9]' $R && grep -q 'click=True' $R && grep -q 'WINT click dialog' $L"
  chk "a text node's Text (as Orca reads it): text, count, word/sentence/character at an offset, a part" "grep -q 'text=Hello world. Second sentence.' $R && grep -q 'textcount=29' $R && grep -q \"word='world. ' 6-13 sentence='Second sentence.' 13-29 char='e'\" $R && grep -q \"part='world'\" $R"
  chk "no crash" "! grep -aqE 'FATAL EXCEPTION|Fatal signal' $L && ! grep -q 'protocol error' $L"
fi
if [ "$WIN_STYLUS" != 0 ]; then   # stylus (W15): tablet-v2 tools of the stylus test compositor (tests/tablet; WIN_WLR_ROOT: wlroots' headers)
  S=stylus; G=$O/gui-$S; L=$G/app.log
  if ! TC=$(AHL_WLR_ROOT=$WIN_WLR_ROOT bash $T/broker/tablet/build.sh $O/tablet 2> $O/tablet-build.log | tail -1) || [ ! -x "$TC" ]; then
    echo "info stylus not checked: no stylus test compositor ($TC)" >> $O/summary.txt
  else
    printf '%s\n' 'for i in $(seq 100); do grep -q "WINT resume Main" $2 && break; sleep 0.1; done; F=$1/run/tablet.in' \
      'for c in "in 200 300" "move 210 300" "move 210 300 0.5 30 0" down "move 220 310 0.7 30 0" "button 1" up "button 0" out "ein 200 300" "move 200 300 0.3 0 0" down up out; do echo "$c" > $F; sleep 0.3; done' > $O/stylus.sh
    AHL_COMPOSITOR=tablet AHL_TABLET_COMP=$TC AHL_GUI_DRIVE="bash $O/stylus.sh" AHL_HWUI_RENDERER=skiagl bash $T/broker/gui.sh $T $G $T/broker/win.apk io.github.jimbambuli.ahl.win 10182 "" > $O/gui-$S.txt 2>&1
    chk "the stylus test compositor runs, the window maps" "grep -q 'comp: toplevel mapped' $G/kwin.log && grep -q 'TIME first_frame' $L"
    chk "in range without contact: hover enter and move, tool stylus, source touchscreen|stylus, the stylus device" "grep -q 'stylus ACTION_HOVER_ENTER tool stylus source 0x5002 device wayland-tablet-tool' $L && grep -q 'stylus ACTION_HOVER_MOVE tool stylus' $L"
    chk "contact: down with pressure, tilt and orientation (TouchInputMapper), move with the stylus button, up" "grep -qE 'stylus ACTION_DOWN tool stylus .* pressure 0.50 tilt 0.52 orientation -1.57 buttons 0' $L && grep -qE 'stylus ACTION_MOVE tool stylus .* pressure 0.70 .* buttons 32 at' $L && grep -q 'stylus ACTION_UP tool stylus' $L"
    chk "out of range: hover exit; the eraser as its own tool with its own axes and buttons" "grep -q 'stylus ACTION_HOVER_EXIT tool stylus' $L && grep -qE 'stylus ACTION_DOWN tool eraser .* pressure 0.30 tilt 0.00 orientation [-0-9.]+ buttons 0' $L && grep -q 'stylus ACTION_UP tool eraser' $L"
    chk "no crash" "! grep -aqE 'FATAL EXCEPTION|Fatal signal' $L && ! grep -q 'protocol error' $L"
  fi
fi
for C in $WIN_GUESTS; do   # guest compositors (gui.sh AHL_COMPOSITOR, mutter/phoc): the window comes up there too
  S=$C; G=$O/gui-$C; L=$G/app.log
  AHL_COMPOSITOR=$C AHL_HWUI_RENDERER=skiagl bash $T/broker/gui.sh $T $G $T/broker/win.apk io.github.jimbambuli.ahl.win 10182 "" > $O/gui-$C.txt 2>&1
  chk "the guest compositor runs" "grep -qiE 'Running Mutter|phoc' $G/kwin.log && ! grep -q 'KWin' $G/kwin.log"
  chk "first frame" "grep -q 'TIME first_frame' $L && grep -q 'WINT create Main' $L"
  chk "not KWin: suspended counts only after our own request" "grep -q 'WAYLAND compositor not KWin' $L"
  if [ $C = phoc ]; then   # W4: no minimize offered, the window filled from the start (P0): a phone's task
    chk "a phone's task (W4): fullscreen, not multi-window" "grep -q 'a phone.s task (W4)' $L && grep -q 'WINT mode Main fullscreen' $L"
    chk "... SystemUI's navigation bar (Back; Home and Recents hidden), its inset, no header of ours" "grep -qE 'navigation bar [0-9]+ px shown .*Home hidden: no minimize.*Recents hidden' $L && grep -qE 'WINT insets Main caption 0 nav [1-9]' $L && ! grep -q 'header with Back' $L"
  else
    chk "not a phone: multi-window (freeform)" "grep -q 'WINT mode Main multi-window' $L && ! grep -q 'a phone.s task' $L"
    chk "none chosen: own header with Back, caption inset of its height" "grep -q 'header with Back' $L && grep -qE 'WIN [0-9]+ caption [0-9]+ px shown' $L && grep -qE 'WINT insets Main caption [1-9]' $L"
  fi
  if grep -qE 'WIN [0-9]+ icon ' $L; then echo "info $S window icon: given (xdg-toplevel-icon)" >> $O/summary.txt
  else echo "info $S window icon: none (no xdg-toplevel-icon)" >> $O/summary.txt; fi
  chk "no crash" "! grep -aqE 'FATAL EXCEPTION|Fatal signal' $L && ! grep -q 'protocol error' $L"
done
cat $O/summary.txt; exit $ok
