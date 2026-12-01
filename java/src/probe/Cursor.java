package probe;

import android.view.PointerIcon;

/** PointerIcon (ViewRootImpl -> IInputManager.setPointerIcon) as a shape of the desktop's pointer (cursor-shape-v1). */
final class Cursor {
    static void set(PointerIcon icon) {
        if (!Win.OFF) Win.nCursor(icon == null ? 1 : shape(icon.getType()));
    }

    // wp_cursor_shape_device_v1.shape; an app's own bitmap (TYPE_CUSTOM) is the default pointer
    private static int shape(int type) {
        switch (type) {
            case PointerIcon.TYPE_NULL: return 0;
            case PointerIcon.TYPE_CONTEXT_MENU: return 2;
            case PointerIcon.TYPE_HELP: return 3;
            case PointerIcon.TYPE_HAND: return 4;
            case PointerIcon.TYPE_WAIT: return 6;
            case PointerIcon.TYPE_CELL: return 7;
            case PointerIcon.TYPE_CROSSHAIR: return 8;
            case PointerIcon.TYPE_TEXT: return 9;
            case PointerIcon.TYPE_VERTICAL_TEXT: return 10;
            case PointerIcon.TYPE_ALIAS: return 11;
            case PointerIcon.TYPE_COPY: return 12;
            case PointerIcon.TYPE_NO_DROP: return 14;
            case PointerIcon.TYPE_GRAB: return 16;
            case PointerIcon.TYPE_GRABBING: return 17;
            case PointerIcon.TYPE_HORIZONTAL_DOUBLE_ARROW: return 26;
            case PointerIcon.TYPE_VERTICAL_DOUBLE_ARROW: return 27;
            case PointerIcon.TYPE_TOP_RIGHT_DIAGONAL_DOUBLE_ARROW: return 28;
            case PointerIcon.TYPE_TOP_LEFT_DIAGONAL_DOUBLE_ARROW: return 29;
            case PointerIcon.TYPE_ALL_SCROLL: return 32;
            case PointerIcon.TYPE_ZOOM_IN: return 33;
            case PointerIcon.TYPE_ZOOM_OUT: return 34;
            default: return 1;
        }
    }
}
