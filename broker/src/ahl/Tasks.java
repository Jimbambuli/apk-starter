package ahl;

import android.app.ActivityManager;
import android.app.IApplicationThread;
import android.app.servertransaction.ClientTransaction;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.os.IBinder;
import android.os.RemoteException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * The tasks of the activities, as ActivityTaskManagerService keeps them (Task, ActivityStarter, RootWindowContainer): a task is
 * a stack of activities with an identity (base intent, affinity), the tasks are ordered by when they last came to the front.
 * The desktop shows a task as one window: activities of one process in a task are shown in the toplevel of its lowest one
 * (ahl.WindowLayer.hostOf), one of another process as a child toplevel of the one below (Start.taskParent). As ATMS makes
 * activities invisible, those covered in their task by an opaque one of the same process are paused and stopped, and started
 * and resumed again when they are uncovered (settle); one of another process keeps its own window and stays as it is. Tasks
 * of different windows stay resumed side by side, as freeform tasks on a desktop.
 */
final class Tasks {
    private Tasks() {}

    static final class Task {
        final int id; int userId, effectiveUid;
        String affinity, rootAffinity;
        Intent intent;                 // base intent (Task.intent)
        ComponentName realActivity, origActivity;
        boolean neverRelinquish = true;
        long front;                    // when it last came to the front
        boolean fullscreen;            // put to fullscreen by Activity.requestFullscreenMode, its window to return to
        final ArrayList<Am.Start> acts = new ArrayList<>();   // bottom first
        Task(int id) { this.id = id; }
        /** Task.isSameIntentFilter */
        boolean sameIntentFilter(Am.Start r) {
            Intent i = new Intent(r.intent);
            if (Objects.equals(realActivity, component(r)) && intent != null) i.setComponent(intent.getComponent());
            return i.filterEquals(intent);
        }
    }

    static final Object LOCK = new Object();
    static final ArrayList<Task> ALL = new ArrayList<>();
    private static long fronts;

    static boolean live(Am.Start s) { return s != null && !s.died && !s.finishing; }
    static ComponentName component(Am.Start s) { return new ComponentName(s.ai.packageName, Am.activity(s.ai)); }

    /** Task.getTopNonFinishingActivity */
    static Am.Start top(Task t) {
        synchronized (LOCK) { for (int i = t.acts.size() - 1; i >= 0; i--) if (live(t.acts.get(i))) return t.acts.get(i); }
        return null;
    }
    /** the root activity (bottom, not finishing) */
    static Am.Start root(Task t) {
        synchronized (LOCK) { for (Am.Start s : t.acts) if (live(s)) return s; }
        return null;
    }
    static boolean isRoot(Am.Start s) { return s.task != null && root(s.task) == s; }
    static void toFront(Task t) { synchronized (LOCK) { t.front = ++fronts; } }
    static boolean isFront(Task t) { synchronized (LOCK) { return !ordered().isEmpty() && ordered().get(0) == t; } }

    /** the tasks with an activity, the front one first */
    static List<Task> ordered() {
        ArrayList<Task> l = new ArrayList<>();
        synchronized (LOCK) { for (Task t : ALL) if (top(t) != null) l.add(t); }
        l.sort((a, b) -> Long.compare(b.front, a.front));
        return l;
    }
    static Task byId(int id) { for (Task t : ordered()) if (t.id == id) return t; return null; }

    /** a new task for the activity (ActivityStarter.setNewTask): its id is the activity's sequence number */
    static Task create(Am.Start r) {
        Task t = new Task((int) r.seq);
        t.userId = android.os.UserHandle.getUserId(r.uid);
        setIntent(t, r);
        synchronized (LOCK) { ALL.add(t); }
        return t;
    }
    /** Task.setIntent(ActivityRecord) */
    static void setIntent(Task t, Am.Start r) {
        boolean update = t.intent == null || (!t.neverRelinquish && (t.effectiveUid == android.os.Process.SYSTEM_UID
                || t.effectiveUid == r.ai.applicationInfo.uid));
        if (!update) return;
        t.neverRelinquish = (r.ai.flags & ActivityInfo.FLAG_RELINQUISH_TASK_IDENTITY) == 0;
        t.affinity = r.ai.taskAffinity;
        if (t.intent == null) t.rootAffinity = t.affinity;
        t.effectiveUid = r.ai.applicationInfo.uid;
        Intent i = new Intent(r.intent);
        i.setSelector(null); i.setSourceBounds(null);
        t.intent = i;
        t.realActivity = component(r);
        t.origActivity = r.ai.targetActivity != null ? r.intent.getComponent() : null;
    }
    /** Task.updateEffectiveIntent: the identity of the root, or of the activity a relinquishing root hands it to */
    static void updateEffectiveIntent(Task t) {
        Am.Start root = null;
        synchronized (LOCK) {
            for (Am.Start r : t.acts) {
                if (!live(r)) continue;
                if (root == null) root = r;
                int uid = root == r ? t.effectiveUid : r.ai.applicationInfo.uid;
                if ((root.ai.flags & ActivityInfo.FLAG_RELINQUISH_TASK_IDENTITY) == 0
                        || (root.ai.applicationInfo.uid != android.os.Process.SYSTEM_UID && root.ai.applicationInfo.uid != uid)) break;
                root = r;
            }
        }
        if (root != null) setIntent(t, root);
    }

    /** the activity joins the top of the task (Task.addChild); what is below it in the task, its affinity */
    static void add(Task t, Am.Start r) {
        synchronized (LOCK) { if (!ALL.contains(t)) ALL.add(t); t.acts.remove(r); t.acts.add(r); r.task = t; relink(t); }
        updateEffectiveIntent(t);
    }
    /** the activity leaves its task (finished, or its process died) */
    static void remove(Am.Start r) {
        Task t = r.task;
        if (t == null) return;
        synchronized (LOCK) { t.acts.remove(r); relink(t); if (t.acts.isEmpty()) ALL.remove(t); }
        updateEffectiveIntent(t);
    }
    /** Start.below and Start.affinity from the order in the task */
    static void relink(Task t) {
        Am.Start b = null;
        for (Am.Start s : t.acts) { if (!live(s)) continue; s.below = b; s.affinity = t.affinity; b = s; }
    }
    /** Task.moveActivityToFront (REORDER_TO_FRONT) */
    static boolean moveToTop(Am.Start r) {
        Task t = r.task;
        synchronized (LOCK) {
            if (top(t) == r) return false;
            t.acts.remove(r); t.acts.add(r); relink(t);
        }
        updateEffectiveIntent(t);
        return true;
    }

    /** RootWindowContainer.findTask (FindTaskResult): a task whose root is the activity (or the same document), else one
     *  of its affinity; tasks topped by a singleInstance activity are not candidates */
    static Task findTask(ActivityInfo ai, Intent intent, int userId) {
        ComponentName cls = ai.targetActivity != null ? new ComponentName(ai.packageName, ai.targetActivity) : intent.getComponent();
        boolean doc = intent.isDocument();
        android.net.Uri data = doc ? intent.getData() : null;
        Task candidate = null;
        for (Task t : ordered()) {
            if (t.userId != userId) continue;
            Am.Start r = top(t);
            if (r == null || r.ai.launchMode == ActivityInfo.LAUNCH_SINGLE_INSTANCE) continue;
            boolean tdoc = t.intent != null && t.intent.isDocument();
            android.net.Uri tdata = tdoc ? t.intent.getData() : null;
            if (t.realActivity != null && t.realActivity.equals(cls) && Objects.equals(data, tdata)) return t;
            if (!doc && !tdoc && candidate == null && t.rootAffinity != null && t.rootAffinity.equals(ai.taskAffinity)) candidate = t;
        }
        return candidate;
    }
    /** RootWindowContainer.findActivity (singleInstance): the activity in any task */
    static Am.Start findActivity(ActivityInfo ai, int userId) {
        for (Task t : ordered()) {
            if (t.userId != userId) continue;
            synchronized (LOCK) { for (int i = t.acts.size() - 1; i >= 0; i--) { Am.Start s = t.acts.get(i); if (live(s) && Am.same(s.ai, ai)) return s; } }
        }
        return null;
    }
    /** Task.findActivityInHistory, from the top */
    static Am.Start inHistory(Task t, ActivityInfo ai) {
        synchronized (LOCK) { for (int i = t.acts.size() - 1; i >= 0; i--) { Am.Start s = t.acts.get(i); if (live(s) && Am.same(s.ai, ai)) return s; } }
        return null;
    }

    /** finishes the activity (finishIfPossible); with others: mark all first, so none of them is uncovered in between */
    static void finish(List<Am.Start> l, String why) {
        for (Am.Start x : l) x.finishing = true;
        for (Am.Start x : l) {
            D.log("broker: " + why + ": " + x.ai.name + " finishes");
            if (x.token != null) Am.ACC.finishActivity(x.token, android.app.Activity.RESULT_CANCELED, null, 0);
        }
    }
    /** Task.performClearTaskForReuse */
    static void clearTask(Task t) {
        ArrayList<Am.Start> l = new ArrayList<>();
        synchronized (LOCK) { for (int i = t.acts.size() - 1; i >= 0; i--) if (live(t.acts.get(i))) l.add(t.acts.get(i)); }
        finish(l, "CLEAR_TASK");
    }
    /** Task.performClearTop: the activities over the newest instance finish; a standard one without SINGLE_TOP (and not a
     *  document into its existing task) finishes too and is returned finishing. finished[0]: how many finished. */
    static Am.Start clearTop(Task t, ActivityInfo ai, int flags, int[] finished) {
        Am.Start x = inHistory(t, ai);
        if (x == null) return null;
        ArrayList<Am.Start> over = new ArrayList<>();
        synchronized (LOCK) { for (int i = t.acts.size() - 1; i >= 0 && t.acts.get(i) != x; i--) if (live(t.acts.get(i))) over.add(t.acts.get(i)); }
        if (x.ai.launchMode == ActivityInfo.LAUNCH_MULTIPLE && (flags & Intent.FLAG_ACTIVITY_SINGLE_TOP) == 0 && !intoExisting(flags)) over.add(x);
        finished[0] = over.size();
        finish(over, "CLEAR_TOP");
        return x;
    }
    static boolean intoExisting(int flags) {
        return (flags & Intent.FLAG_ACTIVITY_NEW_DOCUMENT) != 0 && (flags & Intent.FLAG_ACTIVITY_MULTIPLE_TASK) == 0;
    }

    /**
     * RootWindowContainer.ensureActivitiesVisible + resumeFocusedTasksTopActivities for one task: from the top, the activities
     * down to the first opaque one are visible, the top one resumed; below that, those of the top one's process are paused and
     * stopped (a noHistory one finishes, ActivityRecord.makeInvisible), and once uncovered started and resumed again.
     */
    static void settle(Task t) {
        updateTopResumed();
        if (t == null) return;
        ArrayList<Am.Start> l = new ArrayList<>(), hide = new ArrayList<>(), show = new ArrayList<>(), gone = new ArrayList<>();
        synchronized (LOCK) { for (int i = t.acts.size() - 1; i >= 0; i--) if (live(t.acts.get(i))) l.add(t.acts.get(i)); }
        if (l.isEmpty()) return;
        Am.Start top = l.get(0);
        boolean covered = false;
        for (Am.Start s : l) {
            if (!covered) {
                if (s.hidden && s == top) { s.hidden = false; show.add(s); }
                covered = Am.occludes(s);
            } else if (!s.hidden && s.token != null && top.thread != null && s.thread == top.thread) {
                if ((s.ai.flags & ActivityInfo.FLAG_NO_HISTORY) != 0 || (s.intent.getFlags() & Intent.FLAG_ACTIVITY_NO_HISTORY) != 0) gone.add(s);   // ActivityRecord.isNoHistory
                else { s.hidden = true; hide.add(s); }
            }
        }
        for (Am.Start s : hide) lifecycle(s, false);
        for (Am.Start s : show) lifecycle(s, true);
        if (!gone.isEmpty()) finish(gone, "noHistory, covered");
    }
    /** the top resumed activity (ActivityTaskSupervisor.updateTopResumedActivityIfNeeded): the top one of the front task;
     *  TopResumedActivityChangeItem to it and to the one before */
    static Am.Start topResumed;
    static void updateTopResumed() {
        Am.Start now = null, before;
        for (Task t : ordered()) { now = top(t); break; }
        if (now != null && (now.token == null || now.released)) return;   // its process starts, or it is launched anew: launch() settles again
        synchronized (LOCK) { before = topResumed; if (before == now) return; topResumed = now; }
        if (before != null && live(before)) topResumed(before, false);
        if (now != null) topResumed(now, true);
    }
    static void topResumed(Am.Start s, boolean on) {
        IApplicationThread th = Am.PROCS.get(s.proc);
        // ActivityRecord.scheduleTopResumedActivityChanged: only to an instance in its process (attachedToProcess): not to one
        // released there, nor to a new process of the same name after its own ended
        if (th == null || s.token == null || s.released || s.thread != null && th.asBinder() != s.thread) return;
        ClientTransaction ct = new ClientTransaction(th);
        ct.addTransactionItem(new android.app.servertransaction.TopResumedActivityChangeItem(s.token, on));
        try { th.scheduleTransaction(ct); } catch (RemoteException e) { D.log("broker: top resumed: " + e); }
    }
    /** PauseActivityItem + StopActivityItem, or StartActivityItem + ResumeActivityItem */
    static void lifecycle(Am.Start s, boolean visible) {
        IApplicationThread th = Am.PROCS.get(s.proc);
        if (th == null || s.token == null) return;
        D.log("broker: " + s.ai.name + (visible ? " uncovered in its task: start, resume" : " covered in its task: pause, stop"));
        if (visible && s.released) {   // its instance was released: launched anew with its state
            s.released = false;
            try { Am.schedule(th, s); } catch (RemoteException e) { D.log("broker: lifecycle: " + e); }
            return;
        }
        ClientTransaction ct = new ClientTransaction(th);
        if (visible) {
            ct.addTransactionItem(new android.app.servertransaction.StartActivityItem(s.token, null));
            ct.addTransactionItem(new android.app.servertransaction.ResumeActivityItem(s.token, true, false));
        } else {
            ct.addTransactionItem(new android.app.servertransaction.PauseActivityItem(s.token, false, false, false, false));
            ct.addTransactionItem(new android.app.servertransaction.StopActivityItem(s.token));
        }
        try { th.scheduleTransaction(ct); } catch (RemoteException e) { D.log("broker: lifecycle: " + e); }
    }
}
