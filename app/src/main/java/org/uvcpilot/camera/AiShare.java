package org.uvcpilot.camera;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.*;
import android.content.pm.*;
import android.net.Uri;
import android.os.Build;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.InputType;
import android.util.TypedValue;
import android.view.View;
import android.widget.*;
import java.io.IOException;
import android.database.Cursor;
import android.os.ParcelFileDescriptor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.text.Collator;
import java.util.*;

final class AiShare {
    private static final ExecutorService READS = Executors.newSingleThreadExecutor();
    private static final String PREFS = "uvcpilot_ai_share";
    private static final String KEY_COMP = "target_component";
    private static final String KEY_LABEL = "target_label";
    private static final String KEY_PROMPT = "custom_prompt";
    private static final String KEY_AUTO = "auto_open";
    private static final String MIME_JPEG = "image/jpeg";
    private static final String MIME_MP4 = "video/mp4";

    private static final class Target {
        final String comp, label, customDisplay;
        boolean jpeg, mp4;
        Target(String comp, String label, String customDisplay) {
            this.comp = comp;
            this.label = label;
            this.customDisplay = customDisplay;
        }
        String display() {
            return customDisplay != null ? customDisplay
                    : label + ((jpeg && mp4) ? "" : (jpeg ? " [仅图片]" : " [仅视频]"));
        }
    }

    private AiShare() {}

    public static void settings(Activity a) {
        settings(a, null);
    }

    public static void settings(Activity a, Runnable onSaved) {
        if (a == null || a.isFinishing() || a.isDestroyed()) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            a.runOnUiThread(() -> settings(a, onSaved));
            return;
        }
        SharedPreferences sp = prefs(a);
        String savedComp = sp.getString(KEY_COMP, "");
        String savedLabel = sp.getString(KEY_LABEL, "");
        boolean savedAuto = !savedComp.isEmpty() && sp.getBoolean(KEY_AUTO, false);

        List<Target> options = new ArrayList<>();
        options.add(new Target("", "系统选择器", "系统选择器（每次手动选择）"));
        int selectedIdx = 0;
        for (Target t : loadTargets(a)) {
            options.add(t);
            if (t.comp.equals(savedComp)) selectedIdx = options.size() - 1;
        }
        if (!savedComp.isEmpty() && selectedIdx == 0) {
            String miss = savedLabel.isEmpty() ? savedComp : savedLabel;
            options.add(1, new Target(savedComp, miss, miss + "（当前不可用）"));
            selectedIdx = 1;
        }

        AlertDialog.Builder builder = new AlertDialog.Builder(a);
        Context ctx = builder.getContext();
        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(ctx, 20), dp(ctx, 12), dp(ctx, 20), dp(ctx, 12));

        addView(ctx, root, makeText(ctx, "分享目标应用"), 0);
        List<String> names = new ArrayList<>(options.size());
        for (Target t : options) names.add(t.display());
        ArrayAdapter<String> adapter = new ArrayAdapter<>(ctx, android.R.layout.simple_spinner_item, names);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        Spinner spinner = new Spinner(ctx);
        spinner.setAdapter(adapter);
        spinner.setSelection(selectedIdx);
        addView(ctx, root, spinner, 4);
        TextView packageName = makeText(ctx, "");
        packageName.setTextSize(12f);
        addView(ctx, root, packageName, 2);

        addView(ctx, root, makeText(ctx, "自定义提问词（可选）"), 10);
        EditText promptEdit = new EditText(ctx);
        promptEdit.setText(sp.getString(KEY_PROMPT, ""));
        promptEdit.setHint("随图片或视频附带的问题，留空则不附带");
        promptEdit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        promptEdit.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(8000)});
        promptEdit.setMinLines(2);
        promptEdit.setMaxLines(4);
        addView(ctx, root, promptEdit, 2);

        Button copy = new Button(ctx);
        copy.setText("复制问题");
        copy.setOnClickListener(v -> {
            String text = promptEdit.getText().toString().trim();
            if (text.isEmpty()) { toast(a, "请先输入问题"); return; }
            ClipboardManager clipboard = a.getSystemService(ClipboardManager.class);
            try {
                clipboard.setPrimaryClip(ClipData.newPlainText("UvcPilot", text));
                if (Build.VERSION.SDK_INT < 33) toast(a, "已复制问题");
            } catch (RuntimeException e) { toast(a, "无法复制，请长按问题手动复制"); }
        });
        addView(ctx, root, copy, 3);

        CheckBox autoBox = new CheckBox(ctx);
        autoBox.setText("保存照片或录像后自动打开指定应用");
        autoBox.setEnabled(selectedIdx > 0);
        autoBox.setChecked(selectedIdx > 0 && savedAuto);
        addView(ctx, root, autoBox, 10);

        TextView tip = makeText(ctx, "打开时对方就能读取本次附件。请只选可信应用。请核对会话、附件和问题，自己点发送。部分应用会忽略问题文字。");
        tip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tip.setAlpha(0.75f);
        addView(ctx, root, tip, 6);

        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                Target item = options.get(pos);
                boolean usable = item.jpeg || item.mp4;
                ComponentName cn = ComponentName.unflattenFromString(item.comp);
                packageName.setText(cn == null ? "每次手动选择接收应用" : cn.getPackageName());
                if (!usable || !savedComp.equals(item.comp)) autoBox.setChecked(false);
                autoBox.setEnabled(usable);
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });

        ScrollView scroll = new ScrollView(ctx);
        scroll.addView(root);
        builder.setTitle("AI 分享设置").setView(scroll)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", (d, w) -> {
                    int idx = spinner.getSelectedItemPosition();
                    Target chosen = (idx >= 0 && idx < options.size()) ? options.get(idx) : options.get(0);
                    sp.edit().putString(KEY_COMP, chosen.comp)
                            .putString(KEY_LABEL, chosen.comp.isEmpty() ? "" : chosen.label)
                            .putString(KEY_PROMPT, promptEdit.getText().toString().trim())
                            .putBoolean(KEY_AUTO, (chosen.jpeg || chosen.mp4) && autoBox.isChecked())
                            .apply();
                    if (onSaved != null) onSaved.run();
                }).show();
    }

    public static String summary(Context c) {
        if (c == null) return "";
        SharedPreferences sp = prefs(c);
        String comp = sp.getString(KEY_COMP, "");
        String suffix = sp.getString(KEY_PROMPT, "").trim().isEmpty() ? "" : " · 含提问";
        if (comp.isEmpty()) return "系统选择器 · 手动" + suffix;
        ComponentName cn = ComponentName.unflattenFromString(comp);
        String name = sp.getString(KEY_LABEL, "");
        if (name.isEmpty()) name = cn != null ? cn.getPackageName() : comp;
        if (cn == null || (!supportsMime(c, cn, MIME_JPEG) && !supportsMime(c, cn, MIME_MP4))) return name + "（不可用）";
        return name + (sp.getBoolean(KEY_AUTO, false) ? " · 自动打开" : " · 手动") + suffix;
    }

    static void offer(MainActivity a, Uri uri, boolean automatic) {
        if (a == null || uri == null || !a.canShare(uri)) return;
        SharedPreferences sp = prefs(a);
        String comp = sp.getString(KEY_COMP, "");
        if (!SharePolicy.offer(automatic, sp.getBoolean(KEY_AUTO, false), comp)) return;
        String prompt = sp.getString(KEY_PROMPT, "").trim();
        long request = ++a.shareRequest;
        READS.execute(() -> {
            String mime = verifyMediaUri(a.getApplicationContext(), uri);
            a.runOnUiThread(() -> {
                if (request != a.shareRequest || !a.canShare(uri)) return;
                if (mime == null) {
                    toast(a, "无法读取本次文件，请到相册检查。未分享任何内容");
                    return;
                }
                share(a, uri, mime, comp, prompt);
            });
        });
    }

    private static void share(Activity a, Uri uri, String mime, String comp, String prompt) {
        Intent send = new Intent(Intent.ACTION_SEND).setType(mime)
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        send.setClipData(new ClipData(new ClipDescription("media", new String[]{mime}), new ClipData.Item(uri)));
        if (!prompt.isEmpty()) send.putExtra(Intent.EXTRA_TEXT, prompt);

        if (!comp.isEmpty()) {
            ComponentName cn = ComponentName.unflattenFromString(comp);
            if (cn == null || !supportsMime(a, cn, mime)) {
                toast(a, "指定应用不可用或不支持该媒体格式");
                return;
            }
            launch(a, send.setComponent(cn), "指定应用不可用，已停止分享");
        } else {
            launch(a, Intent.createChooser(send, "分享图片或视频").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "无法打开系统选择器");
        }
    }

    private static String verifyMediaUri(Context context, Uri uri) {
        if (!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())
                || !MediaStore.AUTHORITY.equals(uri.getAuthority())
                || uri.getQuery() != null || uri.getFragment() != null) return null;
        ContentResolver cr = context.getContentResolver();
        String[] columns = {MediaStore.MediaColumns.OWNER_PACKAGE_NAME, MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.MIME_TYPE};
        try (Cursor row = cr.query(uri, columns, null, null, null)) {
            if (row == null || !row.moveToFirst() || row.isNull(2)) return null;
            String mime = row.getString(3);
            try (ParcelFileDescriptor descriptor = cr.openFileDescriptor(uri, "r")) {
                if (descriptor != null && SharePolicy.accepts(uri.getEncodedPath(), mime,
                        row.getString(0), context.getPackageName(), row.getString(1), row.getInt(2),
                        descriptor.getStatSize())) return mime;
            }
        } catch (IOException | RuntimeException unavailable) {
            // The photo may have been moved or removed while the activity was in the background.
        }
        return null;
    }

    private static List<Target> loadTargets(Context c) {
        PackageManager pm = c.getPackageManager();
        String self = c.getPackageName();
        Map<String, Target> map = new LinkedHashMap<>();
        for (String mime : new String[]{MIME_JPEG, MIME_MP4}) {
            for (ResolveInfo ri : querySend(pm, mime, null)) {
                ActivityInfo ai = ri.activityInfo;
                if (!canStart(c, ai) || self.equals(ai.packageName)) continue;
                String flat = new ComponentName(ai.packageName, ai.name).flattenToString();
                Target t = map.get(flat);
                if (t == null) {
                    CharSequence appCs = pm.getApplicationLabel(ai.applicationInfo), actCs = ri.loadLabel(pm);
                    String app = appCs != null ? appCs.toString().trim() : ai.packageName;
                    String act = actCs != null ? actCs.toString().trim() : "";
                    String lbl = (!act.isEmpty() && !act.equalsIgnoreCase(app)) ? app + " (" + act + ")" : app;
                    map.put(flat, t = new Target(flat, lbl, null));
                }
                if (MIME_JPEG.equals(mime)) t.jpeg = true;
                else t.mp4 = true;
            }
        }
        List<Target> out = new ArrayList<>(map.values());
        Collator col = Collator.getInstance(Locale.CHINA);
        Collections.sort(out, (x, y) -> {
            int cmp = col.compare(x.display(), y.display());
            return cmp != 0 ? cmp : x.comp.compareTo(y.comp);
        });
        return out;
    }

    private static boolean supportsMime(Context c, ComponentName cn, String mime) {
        for (ResolveInfo ri : querySend(c.getPackageManager(), mime, cn.getPackageName())) {
            if (canStart(c, ri.activityInfo) && cn.getClassName().equals(ri.activityInfo.name)) return true;
        }
        return false;
    }

    private static boolean canStart(Context c, ActivityInfo ai) {
        return ai != null && ai.enabled && ai.exported
                && (ai.permission == null || c.checkSelfPermission(ai.permission) == PackageManager.PERMISSION_GRANTED);
    }

    @SuppressWarnings("deprecation")
    private static List<ResolveInfo> querySend(PackageManager pm, String mime, String pkg) {
        Intent in = new Intent(Intent.ACTION_SEND).setType(mime);
        if (pkg != null) in.setPackage(pkg);
        return Build.VERSION.SDK_INT >= 33
                ? pm.queryIntentActivities(in, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY))
                : pm.queryIntentActivities(in, PackageManager.MATCH_DEFAULT_ONLY);
    }

    private static void launch(Activity a, Intent intent, String errMsg) {
        a.runOnUiThread(() -> {
            if (a.isFinishing() || a.isDestroyed()) return;
            try { a.startActivity(intent); }
            catch (RuntimeException e) { Toast.makeText(a, errMsg, Toast.LENGTH_SHORT).show(); }
        });
    }

    private static void toast(Activity a, String msg) {
        a.runOnUiThread(() -> {
            if (!a.isFinishing() && !a.isDestroyed()) Toast.makeText(a, msg, Toast.LENGTH_SHORT).show();
        });
    }

    private static TextView makeText(Context ctx, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        return tv;
    }

    private static void addView(Context ctx, LinearLayout root, View v, int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(ctx, topDp);
        root.addView(v, lp);
    }

    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }
    private static int dp(Context c, int dp) { return Math.round(dp * c.getResources().getDisplayMetrics().density); }
}
