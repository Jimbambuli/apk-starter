package probe;

import android.graphics.Rect;
import android.os.Bundle;
import android.os.Process;
import android.os.RemoteException;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.IAccessibilityInteractionConnectionCallback;
import java.util.*;

/**
 * The desktop's assistive technology (screen readers such as Orca; AT-SPI 2 on its own bus) as an accessibility service
 * of this system: while one listens for events (the registry's GetRegisteredEvents, as GTK's and Qt's bridges decide),
 * accessibility is on (Accessibility.state), the app windows register their interaction connections and each app that
 * has one appears on the AT-SPI bus as an application (its own connection, Socket.Embed into the registry's desktop):
 * its windows as frames, below them the windows' nodes (AccessibilityNodeInfo through the window's connection, as
 * AbstractAccessibilityServiceConnection asks them), with name, role, states, extents and actions (Accessible,
 * Component, Action; Text for reading a node's text); focus changes go out as object:state-changed:focused. The desktop does not tell where a window
 * is (xdg-shell): extents are in window coordinates for every coordinate type, as GTK's on Wayland. All on the "dbus" thread.
 */
final class Atspi {
    static final String A = "org.a11y.atspi.", PREFIX = "/org/a11y/atspi/accessible", ROOT = PREFIX + "/root", NULL = "/org/a11y/atspi/null";
    static final String REGISTRY = "org.a11y.atspi.Registry", REGISTRY_PATH = "/org/a11y/atspi/registry";
    static final String XML = "<node><interface name='" + A + "Accessible'>"
            + Mpris.props("Name s Description s Parent (so) ChildCount i Locale s AccessibleId s HelpText s", "read")
            + m("GetChildAtIndex", "i", "(so)") + m("GetChildren", "", "a(so)") + m("GetIndexInParent", "", "i") + m("GetRelationSet", "", "a(ua(so))")
            + m("GetRole", "", "u") + m("GetRoleName", "", "s") + m("GetLocalizedRoleName", "", "s") + m("GetState", "", "au")
            + m("GetAttributes", "", "a{ss}") + m("GetApplication", "", "(so)") + m("GetInterfaces", "", "as")
            + "</interface><interface name='" + A + "Application'>" + Mpris.props("ToolkitName s Version s AtspiVersion s", "read")
            + Mpris.props("Id i", "readwrite") + m("GetLocale", "u", "s")
            + "</interface><interface name='" + A + "Component'>" + m("Contains", "iiu", "b") + m("GetAccessibleAtPoint", "iiu", "(so)")
            + m("GetExtents", "u", "(iiii)") + m("GetPosition", "u", "ii") + m("GetSize", "", "ii") + m("GetLayer", "", "u")
            + m("GetMDIZOrder", "", "n") + m("GrabFocus", "", "b") + m("GetAlpha", "", "d")
            + "</interface><interface name='" + A + "Action'>" + Mpris.props("NActions i", "read") + m("GetDescription", "i", "s")
            + m("GetName", "i", "s") + m("GetLocalizedName", "i", "s") + m("GetKeyBinding", "i", "s") + m("GetActions", "", "a(sss)")
            + m("DoAction", "i", "b") + "</interface><interface name='" + A + "Text'>" + Mpris.props("CharacterCount i CaretOffset i", "read")
            + m("GetText", "ii", "s") + m("GetStringAtOffset", "iu", "sii") + m("GetCharacterAtOffset", "i", "i")
            + m("GetAttributeValue", "is", "s") + m("GetAttributes", "i", "a{ss}ii") + m("GetAttributeRun", "ib", "a{ss}ii")
            + m("GetDefaultAttributes", "", "a{ss}") + m("GetDefaultAttributeSet", "", "a{ss}") + m("GetNSelections", "", "i")
            + m("GetSelection", "i", "ii") + "</interface></node>";
    static String m(String name, String in, String out) {
        StringBuilder b = new StringBuilder("<method name='" + name + "'>");
        for (String t : split(in)) b.append("<arg type='").append(t).append("' direction='in'/>");
        for (String t : split(out)) b.append("<arg type='").append(t).append("' direction='out'/>");
        return b.append("</method>").toString();
    }
    /** The complete types of a signature (as listed in m's arguments). */
    static List<String> split(String sig) {
        List<String> l = new ArrayList<>();
        for (int i = 0; i < sig.length(); ) {
            int j = i;
            while (sig.charAt(j) == 'a') j++;
            char c = sig.charAt(j);
            if (c == '(' || c == '{') {
                int depth = 0;
                do { char d = sig.charAt(j); if (d == '(' || d == '{') depth++; else if (d == ')' || d == '}') depth--; j++; } while (depth > 0);
            } else j++;
            l.add(sig.substring(i, j)); i = j;
        }
        return l;
    }

    // AtspiRole and AtspiStateType (at-spi2-core atspi-constants.h)
    static final int ROLE_CHECK_BOX = 7, ROLE_FRAME = 23, ROLE_IMAGE = 27, ROLE_LABEL = 29, ROLE_LIST = 31, ROLE_PANEL = 39, ROLE_PASSWORD_TEXT = 40,
            ROLE_PROGRESS_BAR = 42, ROLE_PUSH_BUTTON = 43, ROLE_RADIO_BUTTON = 44, ROLE_SCROLL_PANE = 49, ROLE_SLIDER = 51, ROLE_TEXT = 61,
            ROLE_TOGGLE_BUTTON = 62, ROLE_APPLICATION = 75;
    static final int ST_ACTIVE = 1, ST_CHECKED = 4, ST_EDITABLE = 7, ST_ENABLED = 8, ST_FOCUSABLE = 11, ST_FOCUSED = 12, ST_SELECTABLE = 22,
            ST_SELECTED = 23, ST_SENSITIVE = 24, ST_SHOWING = 25, ST_VISIBLE = 30;

    // ---------------------------------------------------------------- is an assistive technology listening?
    private static Dbus control;   // on the AT-SPI bus: the registry's event listeners
    private static volatile boolean listening;
    private static boolean started;
    static boolean listening() { return listening; }

    /** From Accessibility's first client: find the AT-SPI bus (AT_SPI_BUS_ADDRESS, in the Flatpak its proxy; else org.a11y.Bus). */
    static synchronized void start() {
        if (started) return;
        started = true;
        Dbus.EXEC.execute(() -> {
            String env = System.getenv("AT_SPI_BUS_ADDRESS");
            if (env != null && !env.isEmpty()) { connect(env); return; }
            try {
                Dbus s = Dbus.session();
                s.watch("org.a11y.Bus", false, present -> {
                    if (!present || control != null) return;
                    connect((String) s.call("org.a11y.Bus", "/org/a11y/bus", "org.a11y.Bus", "GetAddress", "")[0]);
                });
            } catch (Dbus.Error e) { D.log("broker: atspi: no session bus: " + e.getMessage()); }
        });
    }
    private static void connect(String address) {
        try {
            control = Dbus.open(address); Atspi.address = address;
            control.subscribe(REGISTRY, REGISTRY_PATH, A + "Registry", null, (path, itf, member, args) -> registered());
            registered();
            D.log("broker: atspi: bus " + address.replaceAll(",.*", "") + (listening ? ", listened to" : ", nobody listens"));
        } catch (Dbus.Error e) { D.log("broker: atspi: " + e.getMessage()); control = null; }
    }
    /** EventListenerRegistered/Deregistered: accessibility on while any listener is registered. */
    @SuppressWarnings("unchecked")
    private static void registered() {
        boolean l;
        try { l = !((List<Object>) control.call(REGISTRY, REGISTRY_PATH, A + "Registry", "GetRegisteredEvents", "")[0]).isEmpty(); }
        catch (Dbus.Error e) { l = false; }
        if (l == listening) return;
        listening = l;
        D.log("broker: atspi: " + (l ? "an assistive technology listens" : "nobody listens"));
        Accessibility.service().changed();
    }

    // ---------------------------------------------------------------- applications
    private static final Map<Integer, Atspi> APPS = new HashMap<>();   // by uid
    final int uid; final String pkg; final Dbus bus; final String name; Object[] desktop = {"", NULL};
    private final List<Accessibility.Conn> windows = new ArrayList<>();
    private int id;

    private Atspi(int uid, String pkg, String address) throws Dbus.Error {
        this.uid = uid; this.pkg = pkg;
        bus = Dbus.open(address);
        name = bus.uniqueName();
        bus.exportSubtree(PREFIX, XML, this::call);
        Object[] r = bus.call(REGISTRY, ROOT, A + "Socket", "Embed", "(so)", (Object) new Object[] {name, ROOT});
        desktop = (Object[]) r[0];
        D.log("broker: atspi: " + pkg + " as " + name);
    }
    private static String address;   // of the AT-SPI bus

    /** A window registered its connection (Accessibility): its app appears with it. */
    static void window(Accessibility.Conn c) {
        Dbus.EXEC.execute(() -> {
            if (!listening || control == null) return;
            Atspi a = APPS.get(c.uid);
            try { if (a == null) APPS.put(c.uid, a = new Atspi(c.uid, c.pkg, address)); }
            catch (Dbus.Error e) { D.log("broker: atspi: " + c.pkg + ": " + e.getMessage()); return; }
            a.windows.add(c);
            a.childrenChanged(ROOT, "add", a.windows.size() - 1, "/w" + c.id);
        });
    }
    /** A window went: without windows its app leaves the bus. */
    static void gone(Accessibility.Conn c) {
        Dbus.EXEC.execute(() -> {
            Atspi a = APPS.get(c.uid);
            if (a == null) return;
            int i = a.windows.indexOf(c);
            if (i < 0) return;
            a.windows.remove(i);
            if (!a.windows.isEmpty()) { a.childrenChanged(ROOT, "remove", i, "/w" + c.id); return; }
            APPS.remove(c.uid);
            try { a.bus.call(REGISTRY, ROOT, A + "Socket", "Unembed", "(so)", (Object) new Object[] {a.name, ROOT}); } catch (Dbus.Error e) { }
            a.bus.close();
        });
    }
    /** Focus to a node: object:state-changed:focused (the event of a desktop toolkit). */
    static void event(AccessibilityEvent e) {
        if (e.getEventType() != AccessibilityEvent.TYPE_VIEW_FOCUSED && e.getEventType() != AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED) return;
        int window = e.getWindowId(); long node = e.getSourceNodeId();
        Dbus.EXEC.execute(() -> {
            for (Atspi a : APPS.values()) for (Accessibility.Conn c : a.windows) if (c.id == window)
                a.bus.emit(PREFIX + "/n" + window + "_" + Long.toHexString(node), A + "Event.Object", "StateChanged", "siiva{sv}",
                        "focused", 1, 0, new Dbus.Var("i", 0), new HashMap<String, Object>());
        });
    }
    private void childrenChanged(String path, String op, int index, String child) {
        bus.emit(path, A + "Event.Object", "ChildrenChanged", "siiva{sv}", op, index, 0, new Dbus.Var("(so)", new Object[] {name, PREFIX + child}), new HashMap<String, Object>());
    }

    // ---------------------------------------------------------------- objects: root (the app), w<window>, n<window>_<node>
    private Object[] ref(String rel) { return new Object[] {name, PREFIX + rel}; }
    private Accessibility.Conn conn(int window) { for (Accessibility.Conn c : windows) if (c.id == window) return c; return null; }

    private Object[] call(String path, String itf, String method, Object[] args) throws Exception {
        String rel = path.substring(PREFIX.length());
        if (itf.equals(Dbus.PROPS)) {
            if (method.equals("Set")) { if ("Id".equals(args[1])) id = ((Number) ((Dbus.Var) args[2]).value).intValue(); return new Object[] {""}; }
            if (method.equals("GetAll")) {
                Map<String, Object> m = new LinkedHashMap<>();
                for (String p : PROPS.getOrDefault((String) args[0], new String[0])) { Dbus.Var v = prop(rel, (String) args[0], p); if (v != null) m.put(p, v); }
                return new Object[] {"a{sv}", m};
            }
            Dbus.Var v = prop(rel, (String) args[0], (String) args[1]);
            if (v == null) throw new Dbus.Error("org.freedesktop.DBus.Error.UnknownProperty", (String) args[1]);
            return new Object[] {"v", v};
        }
        if (rel.equals("/root")) return rootCall(itf, method, args);
        if (rel.startsWith("/w")) return windowCall(Integer.parseInt(rel.substring(2)), itf, method, args);
        int u = rel.indexOf('_');
        if (!rel.startsWith("/n") || u < 0) throw new Dbus.Error("org.freedesktop.DBus.Error.UnknownObject", path);
        int window = Integer.parseInt(rel.substring(2, u));
        AccessibilityNodeInfo n = node(window, Long.parseUnsignedLong(rel.substring(u + 1), 16));
        if (n == null) throw new Dbus.Error("org.freedesktop.DBus.Error.UnknownObject", path);
        return nodeCall(window, n, itf, method, args);
    }
    static final Map<String, String[]> PROPS = Map.of(A + "Accessible", new String[] {"Name", "Description", "Parent", "ChildCount", "Locale", "AccessibleId", "HelpText"},
            A + "Application", new String[] {"ToolkitName", "Version", "AtspiVersion", "Id"}, A + "Action", new String[] {"NActions"},
            A + "Text", new String[] {"CharacterCount", "CaretOffset"});

    private Dbus.Var prop(String rel, String itf, String p) throws Exception {
        String nm, desc = "", acc = ""; Object[] parent; int count, actions = 0;
        if (rel.equals("/root")) {
            if (itf.equals(A + "Application")) switch (p) {
                case "ToolkitName": return new Dbus.Var("s", "Android");
                case "Version": return new Dbus.Var("s", android.os.Build.VERSION.RELEASE);
                case "AtspiVersion": return new Dbus.Var("s", "2.1");
                case "Id": return new Dbus.Var("i", id);
            }
            nm = label(); parent = desktop; count = windows.size();
        } else if (rel.startsWith("/w")) {
            Accessibility.Conn c = conn(Integer.parseInt(rel.substring(2)));
            nm = c == null || c.title == null ? label() : c.title.toString(); parent = ref("/root"); count = c == null ? 0 : 1;
        } else {
            int u = rel.indexOf('_'), window = Integer.parseInt(rel.substring(2, u));
            AccessibilityNodeInfo n = node(window, Long.parseUnsignedLong(rel.substring(u + 1), 16));
            if (n == null) return null;
            if (itf.equals(A + "Text")) switch (p) {
                case "CharacterCount": return new Dbus.Var("i", Text.of(n).count());
                case "CaretOffset": return new Dbus.Var("i", Text.of(n).caret());
            }
            nm = name(n); desc = n.getTooltipText() != null ? n.getTooltipText().toString() : ""; parent = parent(window, n); count = n.getChildCount();
            acc = n.getViewIdResourceName() != null ? n.getViewIdResourceName() : ""; actions = n.getActionList().size();
        }
        switch (p) {
            case "Name": return new Dbus.Var("s", nm);
            case "Description": return new Dbus.Var("s", desc);
            case "Parent": return new Dbus.Var("(so)", parent);
            case "ChildCount": return new Dbus.Var("i", count);
            case "Locale": return new Dbus.Var("s", Locale.getDefault().toLanguageTag().replace('-', '_'));
            case "AccessibleId": return new Dbus.Var("s", acc);
            case "HelpText": return new Dbus.Var("s", "");
            case "NActions": return new Dbus.Var("i", actions);
        }
        return null;
    }
    private String label() {
        try { android.content.Context x = D.systemContext(); return String.valueOf(x.createPackageContext(pkg, 0).getApplicationInfo().loadLabel(x.getPackageManager())); }
        catch (Throwable e) { return pkg; }
    }

    private Object[] rootCall(String itf, String method, Object[] args) throws Exception {
        switch (method) {
            case "GetChildAtIndex": { int i = ((Number) args[0]).intValue(); return new Object[] {"(so)", i >= 0 && i < windows.size() ? ref("/w" + windows.get(i).id) : new Object[] {"", NULL}}; }
            case "GetChildren": { List<Object> l = new ArrayList<>(); for (Accessibility.Conn c : windows) l.add(ref("/w" + c.id)); return new Object[] {"a(so)", l}; }
            case "GetIndexInParent": return new Object[] {"i", -1};
            case "GetRole": return new Object[] {"u", (long) ROLE_APPLICATION};
            case "GetRoleName": case "GetLocalizedRoleName": return new Object[] {"s", "application"};
            case "GetState": return new Object[] {"au", states(0)};
            case "GetInterfaces": return new Object[] {"as", new ArrayList<>(List.of(A + "Accessible", A + "Application"))};
            case "GetLocale": return new Object[] {"s", Locale.getDefault().toLanguageTag().replace('-', '_')};
        }
        return common(method, ref("/root"));
    }
    private Object[] windowCall(int window, String itf, String method, Object[] args) throws Exception {
        Accessibility.Conn c = conn(window);
        if (c == null) throw new Dbus.Error("org.freedesktop.DBus.Error.UnknownObject", "window " + window);
        Accessibility.Conn active = Accessibility.service().window(android.view.accessibility.AccessibilityWindowInfo.ACTIVE_WINDOW_ID);
        switch (method) {
            case "GetChildAtIndex": case "GetChildren": {
                AccessibilityNodeInfo r = node(window, AccessibilityNodeInfo.ROOT_NODE_ID);
                Object[] child = r == null ? new Object[] {"", NULL} : ref("/n" + window + "_" + Long.toHexString(r.getSourceNodeId()));
                if (method.equals("GetChildren")) { List<Object> l = new ArrayList<>(); if (r != null) l.add(child); return new Object[] {"a(so)", l}; }
                return new Object[] {"(so)", child};
            }
            case "GetIndexInParent": return new Object[] {"i", windows.indexOf(c)};
            case "GetRole": return new Object[] {"u", (long) ROLE_FRAME};
            case "GetRoleName": case "GetLocalizedRoleName": return new Object[] {"s", "frame"};
            case "GetState": return new Object[] {"au", states((1L << ST_ENABLED) | (1L << ST_SENSITIVE) | (1L << ST_SHOWING) | (1L << ST_VISIBLE) | (c == active ? 1L << ST_ACTIVE : 0))};
            case "GetInterfaces": return new Object[] {"as", new ArrayList<>(List.of(A + "Accessible", A + "Component"))};
            case "GetExtents": return new Object[] {"(iiii)", new Object[] {0, 0, 0, 0}};
        }
        return component(method, null, common(method, ref("/w" + window)));
    }
    private Object[] nodeCall(int window, AccessibilityNodeInfo n, String itf, String method, Object[] args) throws Exception {
        String self = "/n" + window + "_" + Long.toHexString(n.getSourceNodeId());
        if (itf.equals(A + "Text")) return Text.of(n).call(method, args);
        switch (method) {
            case "GetChildAtIndex": { int i = ((Number) args[0]).intValue(); return new Object[] {"(so)", i >= 0 && i < n.getChildCount() ? ref("/n" + window + "_" + Long.toHexString(n.getChildId(i))) : new Object[] {"", NULL}}; }
            case "GetChildren": { List<Object> l = new ArrayList<>(); for (int i = 0; i < n.getChildCount(); i++) l.add(ref("/n" + window + "_" + Long.toHexString(n.getChildId(i)))); return new Object[] {"a(so)", l}; }
            case "GetIndexInParent": {
                long p = n.getParentNodeId();
                if (p == AccessibilityNodeInfo.UNDEFINED_NODE_ID) return new Object[] {"i", 0};
                AccessibilityNodeInfo pn = node(window, p);
                if (pn != null) for (int i = 0; i < pn.getChildCount(); i++) if (pn.getChildId(i) == n.getSourceNodeId()) return new Object[] {"i", i};
                return new Object[] {"i", -1};
            }
            case "GetRole": return new Object[] {"u", (long) role(n)};
            case "GetRoleName": case "GetLocalizedRoleName": return new Object[] {"s", roleName(role(n))};
            case "GetState": return new Object[] {"au", states(state(n))};
            case "GetInterfaces": {
                List<Object> l = new ArrayList<>(List.of(A + "Accessible", A + "Component", A + "Action"));
                if (n.getText() != null) l.add(A + "Text");
                return new Object[] {"as", l};
            }
            case "GetActions": { List<Object> l = new ArrayList<>(); for (AccessibilityNodeInfo.AccessibilityAction a : n.getActionList()) l.add(new Object[] {actionName(a), label(a), ""}); return new Object[] {"a(sss)", l}; }
            case "GetName": case "GetLocalizedName": case "GetDescription": case "GetKeyBinding": {
                List<AccessibilityNodeInfo.AccessibilityAction> l = n.getActionList(); int i = ((Number) args[0]).intValue();
                if (i < 0 || i >= l.size()) return new Object[] {"s", ""};
                return new Object[] {"s", method.equals("GetKeyBinding") ? "" : method.equals("GetDescription") ? label(l.get(i)) : actionName(l.get(i))};
            }
            case "DoAction": {
                List<AccessibilityNodeInfo.AccessibilityAction> l = n.getActionList(); int i = ((Number) args[0]).intValue();
                return new Object[] {"b", i >= 0 && i < l.size() && perform(window, n.getSourceNodeId(), l.get(i).getId())};
            }
            case "GrabFocus": return new Object[] {"b", perform(window, n.getSourceNodeId(), AccessibilityNodeInfo.ACTION_FOCUS)};
        }
        return component(method, n, common(method, ref(self)));
    }
    private Object[] common(String method, Object[] self) throws Dbus.Error {
        switch (method) {
            case "GetRelationSet": return new Object[] {"a(ua(so))", new ArrayList<>()};
            case "GetAttributes": { Map<String, Object> m = new LinkedHashMap<>(); m.put("toolkit", "Android"); return new Object[] {"a{ss}", m}; }
            case "GetApplication": return new Object[] {"(so)", ref("/root")};
        }
        return null;
    }
    /** Component: the node's bounds in its window (the window's own position is the desktop's). */
    private Object[] component(String method, AccessibilityNodeInfo n, Object[] done) throws Dbus.Error {
        if (done != null) return done;
        Rect b = new Rect();
        if (n != null) n.getBoundsInWindow(b);
        switch (method) {
            case "GetExtents": return new Object[] {"(iiii)", new Object[] {b.left, b.top, b.width(), b.height()}};
            case "GetPosition": return new Object[] {"ii", b.left, b.top};
            case "GetSize": return new Object[] {"ii", b.width(), b.height()};
            case "GetLayer": return new Object[] {"u", 3L};   // ATSPI_LAYER_WIDGET
            case "GetMDIZOrder": return new Object[] {"n", 0};
            case "GetAlpha": return new Object[] {"d", 1.0};
            case "Contains": return new Object[] {"b", false};
            case "GetAccessibleAtPoint": return new Object[] {"(so)", new Object[] {"", NULL}};
            case "GrabFocus": return new Object[] {"b", false};
        }
        throw new Dbus.Error("org.freedesktop.DBus.Error.UnknownMethod", method);
    }

    private Object[] parent(int window, AccessibilityNodeInfo n) {
        long p = n.getParentNodeId();
        return p == AccessibilityNodeInfo.UNDEFINED_NODE_ID ? ref("/w" + window) : ref("/n" + window + "_" + Long.toHexString(p));
    }
    static String name(AccessibilityNodeInfo n) {
        CharSequence s = n.getContentDescription();
        if (s == null || s.length() == 0) s = n.getText();
        if ((s == null || s.length() == 0) && n.getHintText() != null) s = n.getHintText();
        return s == null ? "" : s.toString();
    }
    /** The class names of the framework's widgets (AccessibilityNodeInfo.getClassName: their getAccessibilityClassName). */
    static int role(AccessibilityNodeInfo n) {
        String c = String.valueOf(n.getClassName());
        switch (c) {
            case "android.widget.Button": case "android.widget.ImageButton": return ROLE_PUSH_BUTTON;
            case "android.widget.CheckBox": return ROLE_CHECK_BOX;
            case "android.widget.RadioButton": return ROLE_RADIO_BUTTON;
            case "android.widget.Switch": case "android.widget.ToggleButton": return ROLE_TOGGLE_BUTTON;
            case "android.widget.EditText": return n.isPassword() ? ROLE_PASSWORD_TEXT : ROLE_TEXT;
            case "android.widget.TextView": return ROLE_LABEL;
            case "android.widget.ImageView": return ROLE_IMAGE;
            case "android.widget.SeekBar": return ROLE_SLIDER;
            case "android.widget.ProgressBar": return ROLE_PROGRESS_BAR;
            case "android.widget.ListView": case "android.widget.GridView": case "androidx.recyclerview.widget.RecyclerView": return ROLE_LIST;
            case "android.widget.ScrollView": case "android.widget.HorizontalScrollView": return ROLE_SCROLL_PANE;
        }
        return n.isClickable() ? ROLE_PUSH_BUTTON : ROLE_PANEL;
    }
    /** atspi_role_get_name of the roles used here. */
    static String roleName(int r) {
        switch (r) {
            case ROLE_CHECK_BOX: return "check box"; case ROLE_IMAGE: return "image"; case ROLE_LABEL: return "label"; case ROLE_LIST: return "list";
            case ROLE_PASSWORD_TEXT: return "password text"; case ROLE_PROGRESS_BAR: return "progress bar"; case ROLE_PUSH_BUTTON: return "push button";
            case ROLE_RADIO_BUTTON: return "radio button"; case ROLE_SCROLL_PANE: return "scroll pane"; case ROLE_SLIDER: return "slider";
            case ROLE_TEXT: return "text"; case ROLE_TOGGLE_BUTTON: return "toggle button";
        }
        return "panel";
    }
    static long state(AccessibilityNodeInfo n) {
        long s = 0;
        if (n.isEnabled()) s |= (1L << ST_ENABLED) | (1L << ST_SENSITIVE);
        if (n.isVisibleToUser()) s |= (1L << ST_SHOWING) | (1L << ST_VISIBLE);
        if (n.isFocusable()) s |= 1L << ST_FOCUSABLE;
        if (n.isFocused()) s |= 1L << ST_FOCUSED;
        if (n.isChecked()) s |= 1L << ST_CHECKED;
        if (n.isSelected()) s |= 1L << ST_SELECTED;
        if (n.isEditable()) s |= 1L << ST_EDITABLE;
        return s;
    }
    private static List<Object> states(long s) { return new ArrayList<>(List.of(s & 0xffffffffL, s >>> 32)); }
    /** AT-SPI's action names (GTK's "click", "press") for the standard actions, else the Android action's own. */
    static String actionName(AccessibilityNodeInfo.AccessibilityAction a) {
        if (a.getId() == AccessibilityNodeInfo.ACTION_CLICK) return "click";
        if (a.getId() == AccessibilityNodeInfo.ACTION_LONG_CLICK) return "long-click";
        return label(a).toLowerCase(Locale.ROOT).replace(' ', '-');
    }
    static String label(AccessibilityNodeInfo.AccessibilityAction a) {
        return a.getLabel() != null ? a.getLabel().toString() : a.toString().replaceAll("^AccessibilityAction: (ACTION_)?| - .*$", "").replace('_', ' ');
    }

    // ---------------------------------------------------------------- Text: a node's text for reading
    /**
     * AT-SPI's Text of a node with text (AccessibilityNodeInfo.getText; GTK has it on labels and entries alike): offsets in
     * characters (code points), caret and selection from getTextSelectionStart/End. Segments at an offset as ATK defines
     * them (from the start of the segment to the start of the next): words by BreakIterator, starting at a letter or digit
     * (AOSP's AccessibilityIterators.WordTextSegmentIterator), sentences by BreakIterator, lines and paragraphs at '\n'
     * (the node carries no layout, so a wrapped line is not a line here). No attributes (Android's spans stay unread).
     */
    static final class Text {
        // AtspiTextGranularity
        static final int CHAR = 0, WORD = 1, SENTENCE = 2, LINE = 3, PARAGRAPH = 4;
        final String s; final int start, end;
        private Text(AccessibilityNodeInfo n) {
            s = n.getText() == null ? "" : n.getText().toString(); start = n.getTextSelectionStart(); end = n.getTextSelectionEnd();
        }
        static Text of(AccessibilityNodeInfo n) { return new Text(n); }
        int count() { return s.codePointCount(0, s.length()); }
        int caret() { return Math.max(cp(end), 0); }   // no selection (-1): the start, as a label without caret in GTK
        private int index(int cp) { return s.offsetByCodePoints(0, Math.max(0, Math.min(cp, count()))); }
        private int cp(int index) { return index < 0 ? -1 : s.codePointCount(0, Math.min(index, s.length())); }
        private Object[] segment(int a, int b) { return new Object[] {"sii", s.substring(a, b), cp(a), cp(b)}; }

        Object[] call(String method, Object[] args) throws Dbus.Error {
            switch (method) {
                case "GetText": {
                    int a = ((Number) args[0]).intValue(), b = ((Number) args[1]).intValue();
                    int i = index(a), j = b < 0 ? s.length() : index(b);
                    return new Object[] {"s", i < j ? s.substring(i, j) : ""};
                }
                case "GetStringAtOffset": return at(((Number) args[0]).intValue(), ((Number) args[1]).intValue());
                case "GetCharacterAtOffset": {
                    int o = ((Number) args[0]).intValue();
                    return new Object[] {"i", o >= 0 && o < count() ? s.codePointAt(index(o)) : 0};
                }
                case "GetAttributeValue": return new Object[] {"s", ""};
                case "GetAttributes": case "GetAttributeRun": return new Object[] {"a{ss}ii", new LinkedHashMap<String, Object>(), 0, count()};
                case "GetDefaultAttributes": case "GetDefaultAttributeSet": return new Object[] {"a{ss}", new LinkedHashMap<String, Object>()};
                case "GetNSelections": return new Object[] {"i", start >= 0 && end >= 0 && start != end ? 1 : 0};
                case "GetSelection": {
                    boolean has = ((Number) args[0]).intValue() == 0 && start >= 0 && end >= 0 && start != end;
                    return new Object[] {"ii", has ? cp(Math.min(start, end)) : 0, has ? cp(Math.max(start, end)) : 0};
                }
            }
            throw new Dbus.Error("org.freedesktop.DBus.Error.UnknownMethod", method);
        }
        private Object[] at(int offset, int granularity) {
            if (offset < 0 || offset > count() || s.isEmpty()) return new Object[] {"sii", "", 0, 0};
            int i = index(offset);
            switch (granularity) {
                case CHAR: return i < s.length() ? segment(i, i + Character.charCount(s.codePointAt(i))) : segment(i, i);
                case WORD: {
                    java.text.BreakIterator b = java.text.BreakIterator.getWordInstance(); b.setText(s);
                    int a = 0, z = s.length();
                    for (int k = b.first(); k != java.text.BreakIterator.DONE; k = b.next()) {
                        boolean wordStart = k < s.length() && Character.isLetterOrDigit(s.codePointAt(k));
                        if (!wordStart) continue;
                        if (k <= i) a = k; else { z = k; break; }
                    }
                    return segment(a, z);
                }
                case SENTENCE: {
                    java.text.BreakIterator b = java.text.BreakIterator.getSentenceInstance(); b.setText(s);
                    int z = i >= s.length() ? s.length() : b.following(i), a = b.preceding(z == java.text.BreakIterator.DONE ? s.length() : z);
                    return segment(Math.max(a, 0), z == java.text.BreakIterator.DONE ? s.length() : z);
                }
                default: {   // LINE, PARAGRAPH
                    int a = i == 0 ? 0 : s.lastIndexOf('\n', i - 1) + 1, z = s.indexOf('\n', i);
                    return segment(a, z < 0 ? s.length() : z + 1);
                }
            }
        }
    }

    // ---------------------------------------------------------------- the window's interaction connection
    private static final float[] IDENTITY = new float[] {1, 0, 0, 0, 1, 0, 0, 0, 1};
    private static int seq;
    /** The answer of one query (the callback of AbstractAccessibilityServiceConnection's caller). */
    private static final class Answer extends IAccessibilityInteractionConnectionCallback.Stub {
        AccessibilityNodeInfo node; Boolean ok; boolean done;
        private synchronized void set(AccessibilityNodeInfo n, Boolean b) { if (!done) { node = n; ok = b; done = true; notifyAll(); } }
        public void setFindAccessibilityNodeInfoResult(AccessibilityNodeInfo i, int id) { set(i, null); }
        public void setFindAccessibilityNodeInfosResult(List<AccessibilityNodeInfo> l, int id) { set(l == null || l.isEmpty() ? null : l.get(0), null); }
        public void setPrefetchAccessibilityNodeInfoResult(List<AccessibilityNodeInfo> l, int id) { }
        public void setPerformAccessibilityActionResult(boolean b, int id) { set(null, b); }
        public void sendTakeScreenshotOfWindowError(int code, int id) { }
        public void sendAttachOverlayResult(int result, int id) { }
        synchronized boolean await() throws InterruptedException {
            long end = android.os.SystemClock.uptimeMillis() + 5000;
            while (!done) { long w = end - android.os.SystemClock.uptimeMillis(); if (w <= 0) return false; wait(w); }
            return true;
        }
    }
    private AccessibilityNodeInfo node(int window, long id) throws RemoteException, InterruptedException {
        Accessibility.Conn c = conn(window);
        if (c == null) return null;
        Answer a = new Answer();
        c.remote.findAccessibilityNodeInfoByAccessibilityId(id, null, ++seq, a, AccessibilityNodeInfo.FLAG_SERVICE_REQUESTS_REPORT_VIEW_IDS,
                Process.myPid(), Thread.currentThread().getId(), null, IDENTITY, null);
        return a.await() ? a.node : null;
    }
    private boolean perform(int window, long id, int action) throws RemoteException, InterruptedException {
        Accessibility.Conn c = conn(window);
        if (c == null) return false;
        Answer a = new Answer();
        c.remote.performAccessibilityAction(id, action, null, ++seq, a, 0, Process.myPid(), Thread.currentThread().getId());
        return a.await() && Boolean.TRUE.equals(a.ok);
    }
}
