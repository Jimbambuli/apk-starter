package ahl;

import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import java.util.ArrayList;
import java.util.List;

/**
 * Timers at a point in time (AlarmManagerService's timerfds): elapsed realtime, which goes on while the desktop is suspended
 * (a ScheduledExecutorService stands still then), or wall clock, also when it is set. Due in suspend: at resume; the
 * desktop is not woken. The thread is there while a timer is.
 */
final class Clock {
    static final class Timer {
        final boolean rtc; final long at; final Runnable r;
        Timer(boolean rtc, long at, Runnable r) { this.rtc = rtc; this.at = at; this.r = r; }
        void cancel() { synchronized (TIMERS) { if (TIMERS.remove(this)) arm(); } }
    }
    private static final List<Timer> TIMERS = new ArrayList<>();
    private static ParcelFileDescriptor[] fds;   // elapsed, RTC
    private static Thread thread;
    /** Runs when the wall clock was set (the RTC timerfd is cancelled; only while a wall clock timer is armed). */
    static volatile Runnable onSet;

    /** timerfd of CLOCK_BOOTTIME or CLOCK_REALTIME; armed at an absolute time in ms (also woken when the clock is set), 0: not */
    private static native int nTimer(boolean rtc);
    private static native void nArm(int fd, boolean rtc, long ms);

    static long now(boolean rtc) { return rtc ? System.currentTimeMillis() : android.os.SystemClock.elapsedRealtime(); }

    /** r runs on Scheduling.TIMER at the time (elapsedRealtime or currentTimeMillis). */
    static Timer at(boolean rtc, long at, Runnable r) {
        Timer t = new Timer(rtc, at, r);
        synchronized (TIMERS) {
            if (fds == null) fds = new ParcelFileDescriptor[] {ParcelFileDescriptor.adoptFd(nTimer(false)), ParcelFileDescriptor.adoptFd(nTimer(true))};
            TIMERS.add(t);
            arm();
            if (thread == null) {
                thread = new Thread(Clock::run, "clock");
                thread.setDaemon(true);
                thread.start();
            }
        }
        return t;
    }
    /** TIMERS held */
    private static void arm() {
        for (int c = 0; c < 2; c++) {
            long first = 0;
            for (Timer t : TIMERS) if (t.rtc == (c == 1) && (first == 0 || t.at < first)) first = Math.max(1, t.at);
            nArm(fds[c].getFd(), c == 1, first);
        }
        if (TIMERS.isEmpty()) nArm(fds[0].getFd(), false, 1);   // the thread ends
    }
    private static void run() {
        StructPollfd[] p = new StructPollfd[2];
        for (int c = 0; c < 2; c++) { p[c] = new StructPollfd(); p[c].fd = fds[c].getFileDescriptor(); p[c].events = (short) OsConstants.POLLIN; }
        while (true) {
            try { Os.poll(p, -1); } catch (ErrnoException e) { if (e.errno != OsConstants.EINTR) D.log("broker: clock: " + e); }
            synchronized (TIMERS) {
                for (int c = 0; c < 2; c++) try { Os.read(fds[c].getFileDescriptor(), new byte[8], 0, 8); }
                catch (ErrnoException e) { if (e.errno == OsConstants.ECANCELED && onSet != null) Scheduling.TIMER.execute(onSet); }   // else not due
                catch (java.io.IOException e) { /* not due */ }
                for (Timer t : new ArrayList<>(TIMERS)) if (now(t.rtc) >= t.at) { TIMERS.remove(t); Scheduling.TIMER.execute(t.r); }
                if (TIMERS.isEmpty()) { thread = null; return; }
                arm();
            }
        }
    }
}
