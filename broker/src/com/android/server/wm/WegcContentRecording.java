package com.android.server.wm;

import android.view.ContentRecordingSession;

/**
 * What MediaProjectionManagerService asks of WindowManagerService: ContentRecordingController takes the session of a
 * projection's virtual display and mirrors its content there. Here the content is the desktop's ScreenCast stream that
 * the app process draws into the display (Host, probe.ScreenCapture); false as WM's when nobody can record it.
 */
public final class WegcContentRecording extends WindowManagerInternal {
    public interface Host { boolean record(ContentRecordingSession session); }
    public static volatile Host host;

    @Override public boolean setContentRecordingSession(ContentRecordingSession incomingSession) {
        Host h = host;
        return h != null && h.record(incomingSession);
    }
}
