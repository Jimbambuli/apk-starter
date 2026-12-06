package io.github.jimbambuli.ahl.af;

import android.app.assist.AssistStructure;
import android.os.CancellationSignal;
import android.service.autofill.AutofillService;
import android.service.autofill.Dataset;
import android.service.autofill.Field;
import android.service.autofill.FillCallback;
import android.service.autofill.FillRequest;
import android.service.autofill.FillResponse;
import android.service.autofill.Presentations;
import android.service.autofill.SaveCallback;
import android.service.autofill.SaveInfo;
import android.service.autofill.SaveRequest;
import android.view.autofill.AutofillId;
import android.view.autofill.AutofillValue;
import android.widget.RemoteViews;
import java.util.ArrayList;
import java.util.List;

/**
 * The test's autofill service, as a password manager's: one dataset (af-user / af-pass) for a form with user name and
 * password hints, and a save request for both. Logs "AF service ..." into the app's log (same process).
 */
public class Fill extends AutofillService {
    @Override public void onConnected() { Login.log("service connected"); }

    @Override public void onFillRequest(FillRequest request, CancellationSignal cancel, FillCallback callback) {
        List<AssistStructure.ViewNode> nodes = new ArrayList<>();
        AssistStructure s = request.getFillContexts().get(request.getFillContexts().size() - 1).getStructure();
        for (int i = 0; i < s.getWindowNodeCount(); i++) collect(s.getWindowNodeAt(i).getRootViewNode(), nodes);
        AutofillId user = null, password = null;
        StringBuilder hints = new StringBuilder();
        for (AssistStructure.ViewNode n : nodes) {
            String[] h = n.getAutofillHints();
            if (h == null) continue;
            hints.append(' ').append(h[0]);
            if (h[0].equals(android.view.View.AUTOFILL_HINT_USERNAME)) user = n.getAutofillId();
            if (h[0].equals(android.view.View.AUTOFILL_HINT_PASSWORD)) password = n.getAutofillId();
        }
        Login.log("service fill request " + s.getActivityComponent().flattenToShortString() + " views " + nodes.size() + " hints" + hints);
        if (user == null || password == null) { callback.onSuccess(null); return; }
        RemoteViews p = new RemoteViews(getPackageName(), android.R.layout.simple_list_item_1);
        p.setTextViewText(android.R.id.text1, "af-user");
        Presentations ps = new Presentations.Builder().setMenuPresentation(p).build();
        Dataset d = new Dataset.Builder(ps)
                .setField(user, new Field.Builder().setValue(AutofillValue.forText("af-user")).build())
                .setField(password, new Field.Builder().setValue(AutofillValue.forText("af-pass")).build()).build();
        callback.onSuccess(new FillResponse.Builder().addDataset(d)
                .setSaveInfo(new SaveInfo.Builder(SaveInfo.SAVE_DATA_TYPE_USERNAME | SaveInfo.SAVE_DATA_TYPE_PASSWORD,
                        new AutofillId[] {user, password}).build()).build());
    }

    @Override public void onSaveRequest(SaveRequest request, SaveCallback callback) {
        List<AssistStructure.ViewNode> nodes = new ArrayList<>();
        AssistStructure s = request.getFillContexts().get(request.getFillContexts().size() - 1).getStructure();
        for (int i = 0; i < s.getWindowNodeCount(); i++) collect(s.getWindowNodeAt(i).getRootViewNode(), nodes);
        StringBuilder v = new StringBuilder();
        for (AssistStructure.ViewNode n : nodes)
            if (n.getAutofillHints() != null && n.getAutofillValue() != null) v.append(' ').append(n.getAutofillValue().getTextValue());
        Login.log("service save request" + v);
        callback.onSuccess();
    }

    private static void collect(AssistStructure.ViewNode n, List<AssistStructure.ViewNode> out) {
        out.add(n);
        for (int i = 0; i < n.getChildCount(); i++) collect(n.getChildAt(i), out);
    }
}
