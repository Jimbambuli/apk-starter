package io.github.jimbambuli.ahl.desktopfiles;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import java.io.FileNotFoundException;

/**
 * The files of the desktop the broker holds for apps (document "f:N"). Who may read one is the Uri grant the broker
 * made (ContentProvider's permission check before any method here); no roots, nothing to browse. Each document's
 * name, type and file come from the service ahl.app_config ("document", "open").
 */
public final class DesktopDocuments extends DocumentsProvider {
    private static final String SERVICE = "ahl.app_config";
    private static final String[] ROOT = {Root.COLUMN_ROOT_ID, Root.COLUMN_FLAGS, Root.COLUMN_TITLE, Root.COLUMN_DOCUMENT_ID};
    private static final String[] DOCUMENT = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_FLAGS, Document.COLUMN_LAST_MODIFIED};

    private static Bundle call(String method, String id) throws FileNotFoundException {
        IBinder b = ServiceManager.getService(SERVICE);
        if (b == null) throw new IllegalStateException("no service " + SERVICE);
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeString(method);
            data.writeString(id);
            data.writeBundle(null);
            b.transact(IBinder.FIRST_CALL_TRANSACTION, data, reply, 0);
            reply.readException();
            Bundle r = reply.readBundle(DesktopDocuments.class.getClassLoader());
            if (r == null) throw new FileNotFoundException(id);
            return r;
        } catch (RemoteException e) {
            throw e.rethrowAsRuntimeException();
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    @Override public boolean onCreate() { return true; }

    @Override public Cursor queryRoots(String[] projection) { return new MatrixCursor(projection != null ? projection : ROOT); }

    @Override public Cursor queryDocument(String id, String[] projection) throws FileNotFoundException {
        Bundle d = call("document", id);
        MatrixCursor c = new MatrixCursor(projection != null ? projection : DOCUMENT);
        c.newRow().add(Document.COLUMN_DOCUMENT_ID, id).add(Document.COLUMN_DISPLAY_NAME, d.getString("name"))
                .add(Document.COLUMN_MIME_TYPE, d.getString("type")).add(Document.COLUMN_SIZE, d.getLong("size"))
                .add(Document.COLUMN_FLAGS, 0).add(Document.COLUMN_LAST_MODIFIED, null);
        return c;
    }

    @Override public Cursor queryChildDocuments(String parent, String[] projection, String sortOrder) throws FileNotFoundException {
        throw new FileNotFoundException(parent + " is no directory");
    }

    @Override public String getDocumentType(String id) throws FileNotFoundException { return call("document", id).getString("type"); }

    /** read only: the grant is for reading, and a file of the desktop is not changed through here */
    @Override public ParcelFileDescriptor openDocument(String id, String mode, CancellationSignal signal) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new SecurityException(id + ": read only");
        ParcelFileDescriptor f = call("open", id).getParcelable("fd", ParcelFileDescriptor.class);
        if (f == null) throw new FileNotFoundException(id);
        return f;
    }
}
