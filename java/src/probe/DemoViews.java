package probe;

import android.content.Context;
import android.graphics.Color;
import android.view.ViewGroup.LayoutParams;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

/** Same view tree for layoutlib (host JVM) and the Android 16 emulator APK. Only framework classes/resources. */
public final class DemoViews {
    public static TextView title;
    public static ListView list;
    public static Button button;
    public static EditText edit, edit2;
    public static ImageView icon;
    static int clicks;

    public static LinearLayout build(Context c) {
        LinearLayout root = new LinearLayout(c);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);
        root.setPadding(32, 32, 32, 32);
        root.setFocusableInTouchMode(true); // keep focus away from the EditText (no cursor blink)

        title = new TextView(c);
        title.setText("Weg C probe c: keymap, text input, clipboard");
        title.setTextSize(22);
        title.setTextColor(Color.BLACK);
        root.addView(title);

        Button b = new Button(c);
        b.setText("A real android.widget.Button");
        b.setOnClickListener(v -> title.setText("Button clicked " + (++clicks)));
        root.addView(b);
        button = b;

        EditText e = new EditText(c);
        e.setHint("EditText hint");
        root.addView(e);
        edit = e;

        EditText e2 = new EditText(c);   // probe c: second editor with another content type (e-mail)
        e2.setHint("E-mail");
        e2.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        root.addView(e2);
        edit2 = e2;

        ImageView iv = new ImageView(c);
        iv.setImageResource(android.R.drawable.ic_dialog_info);
        root.addView(iv, new LinearLayout.LayoutParams(192, 192));
        icon = iv;

        String[] items = new String[40];
        for (int i = 0; i < items.length; i++) items[i] = "List item " + i;
        list = new ListView(c);
        list.setAdapter(new ArrayAdapter<>(c, android.R.layout.simple_list_item_1, items));
        root.addView(list, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f));
        return root;
    }

    /** Change for frame 2: new text + list scrolled to item 10. */
    public static void change() {
        title.setText("Frame 2: text changed, list scrolled");
        list.setSelection(10);
    }
}
