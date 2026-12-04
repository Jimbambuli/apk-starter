package probe;

import android.os.Binder;
import android.os.Parcel;
import android.os.RemoteException;

/**
 * WindowOrganizerController (IActivityTaskManager.getWindowOrganizerController): the entry to the organizers of the window
 * hierarchy. Here only the task organizers' controller is handed out (MANAGE_ACTIVITY_TASKS, as there); WMShell is not
 * the organizer of our tasks (each a desktop window), so what an organizer would be told or do is not implemented and
 * answers so when asked.
 */
final class WindowOrganizers extends android.window.IWindowOrganizerController.Stub {
    static final WindowOrganizers CONTROLLER = new WindowOrganizers();
    private final Tasks tasks = new Tasks();

    @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }
    public android.window.ITaskOrganizerController getTaskOrganizerController() {
        Am.enforceTasks("getTaskOrganizerController");
        return tasks;
    }

    static final class Tasks extends android.window.ITaskOrganizerController.Stub {
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
    }
}
