package com.example.swipeclean;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.app.PendingIntent;
import android.content.ContentUris;
import android.content.Intent;
import android.content.IntentSender;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.format.Formatter;
import android.util.Size;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.Surface;
import android.view.TextureView;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.text.DateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * SwipeClean: swipe left to bin a photo/video, swipe right to keep it.
 * Binned items go to the system trash (recoverable for ~30 days) after you confirm.
 */
public class MainActivity extends Activity {

    private static final int REQ_PERM = 1;
    private static final int REQ_TRASH = 2;
    private static final int REQ_DELETE = 3;
    private static final String PREF_KEPT = "kept_ids";

    private static final int BG_TOP = Color.rgb(24, 21, 46);
    private static final int BG_BOTTOM = Color.rgb(11, 11, 20);
    private static final int CARD_BG = Color.rgb(30, 28, 48);
    private static final int SURFACE = Color.rgb(36, 34, 58);
    private static final int OUTLINE = Color.rgb(62, 59, 92);
    private static final int RED = Color.rgb(255, 92, 108);
    private static final int GREEN = Color.rgb(45, 215, 127);
    private static final int ACCENT = Color.rgb(123, 97, 255);
    private static final int GREY = Color.rgb(156, 154, 184);
    private static final int TEXT = Color.rgb(244, 243, 255);

    private Typeface fontMedium, fontBold, fontXBold;

    static class Item {
        long id;
        Uri uri;
        boolean video;
        long size;
        long durationMs;
        long dateSec;
    }

    static class Decision {
        final Item item;
        final boolean binned;
        Decision(Item item, boolean binned) { this.item = item; this.binned = binned; }
    }

    private final List<Item> items = new ArrayList<>();
    private final List<Item> binned = new ArrayList<>();
    private final Deque<Decision> history = new ArrayDeque<>();
    private final Set<String> kept = new HashSet<>();
    private int index = 0;
    private int loadToken = 0;
    private boolean animating = false;
    private boolean loading = false;

    // Video playback
    private TextureView videoView;
    private Surface videoSurface;
    private MediaPlayer player;
    private Uri pendingVideo;
    private int videoToken = 0;
    private boolean muted = true;
    private TextView muteBtn;

    private SharedPreferences prefs;
    private final ExecutorService exec = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());

    private LinearLayout root;
    private FrameLayout cardHost;
    private FrameLayout card;
    private ImageView image;
    private TextView info, status, badge, stamp, message;
    private Button emptyBinBtn, binNowBtn, undoBtn, deleteBtn, keepBtn, actionBtn;

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("swipeclean", MODE_PRIVATE);
        kept.addAll(prefs.getStringSet(PREF_KEPT, new HashSet<String>()));
        loadFonts();
        buildUi();
        if (hasMediaPermission()) {
            loadMedia();
        } else {
            requestPermissions(neededPermissions(), REQ_PERM);
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        stopVideo();
        exec.shutdownNow();
    }

    // ---------------------------------------------------------------- permissions

    private String[] neededPermissions() {
        if (Build.VERSION.SDK_INT >= 34) {
            return new String[]{Manifest.permission.READ_MEDIA_IMAGES,
                    Manifest.permission.READ_MEDIA_VIDEO,
                    Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED};
        } else if (Build.VERSION.SDK_INT >= 33) {
            return new String[]{Manifest.permission.READ_MEDIA_IMAGES,
                    Manifest.permission.READ_MEDIA_VIDEO};
        }
        return new String[]{Manifest.permission.READ_EXTERNAL_STORAGE};
    }

    private boolean granted(String p) {
        return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasMediaPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (granted(Manifest.permission.READ_MEDIA_IMAGES) || granted(Manifest.permission.READ_MEDIA_VIDEO)) {
                return true;
            }
            return Build.VERSION.SDK_INT >= 34
                    && granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED);
        }
        return granted(Manifest.permission.READ_EXTERNAL_STORAGE);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode != REQ_PERM) return;
        if (hasMediaPermission()) {
            loadMedia();
        } else {
            showMessage("SwipeClean needs access to your photos and videos to show them to you.",
                    "Open settings", v -> {
                        Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", getPackageName(), null));
                        startActivity(i);
                    });
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Coming back from Settings after granting permission
        if (items.isEmpty() && hasMediaPermission() && message != null
                && message.getVisibility() == View.VISIBLE && binned.isEmpty()) {
            loadMedia();
        } else if (card != null && card.getVisibility() == View.VISIBLE
                && index < items.size() && items.get(index).video && player == null) {
            startVideo(items.get(index).uri);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopVideo();
    }

    // ---------------------------------------------------------------- loading

    private void loadMedia() {
        if (loading) return;
        loading = true;
        showMessage("Loading your photos and videos…", null, null);
        exec.execute(() -> {
            List<Item> found = queryMedia();
            main.post(() -> {
                loading = false;
                items.clear();
                items.addAll(found);
                binned.clear();
                history.clear();
                index = 0;
                showCurrent();
            });
        });
    }

    private List<Item> queryMedia() {
        List<Item> out = new ArrayList<>();
        Uri filesUri = MediaStore.Files.getContentUri("external");
        String[] cols = {
                MediaStore.Files.FileColumns._ID,
                MediaStore.Files.FileColumns.MEDIA_TYPE,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_ADDED,
                MediaStore.MediaColumns.DURATION
        };
        String sel = MediaStore.Files.FileColumns.MEDIA_TYPE + " IN ("
                + MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE + ","
                + MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO + ")";
        String order = MediaStore.MediaColumns.DATE_ADDED + " DESC";
        try (Cursor c = getContentResolver().query(filesUri, cols, sel, null, order)) {
            if (c == null) return out;
            int iId = c.getColumnIndexOrThrow(cols[0]);
            int iType = c.getColumnIndexOrThrow(cols[1]);
            int iSize = c.getColumnIndexOrThrow(cols[2]);
            int iDate = c.getColumnIndexOrThrow(cols[3]);
            int iDur = c.getColumnIndexOrThrow(cols[4]);
            while (c.moveToNext()) {
                long id = c.getLong(iId);
                if (kept.contains(String.valueOf(id))) continue;
                Item it = new Item();
                it.id = id;
                it.video = c.getInt(iType) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO;
                it.uri = ContentUris.withAppendedId(it.video
                        ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                        : MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id);
                it.size = c.getLong(iSize);
                it.dateSec = c.getLong(iDate);
                it.durationMs = c.isNull(iDur) ? 0 : c.getLong(iDur);
                out.add(it);
            }
        } catch (Exception e) {
            main.post(() -> Toast.makeText(this, "Couldn't read media: " + e.getMessage(),
                    Toast.LENGTH_LONG).show());
        }
        return out;
    }

    // ---------------------------------------------------------------- showing cards

    private void showCurrent() {
        stopVideo();
        updateStatus();
        resetCard();
        if (index >= items.size()) {
            if (items.isEmpty() && binned.isEmpty()) {
                showMessage("Nothing left to review. 🎉", kept.isEmpty() ? null : "Review kept items again",
                        v -> resetKept());
            } else if (!binned.isEmpty()) {
                showMessage("You've been through everything.\nTap the red button at the top to bin "
                        + binned.size() + " item(s).", null, null);
            } else {
                showMessage("All done! 🎉", "Review kept items again", v -> resetKept());
            }
            setControlsEnabled(false);
            return;
        }
        message.setVisibility(View.GONE);
        card.setVisibility(View.VISIBLE);
        setControlsEnabled(true);

        Item it = items.get(index);
        badge.setVisibility(it.video ? View.VISIBLE : View.GONE);
        badge.setText(it.video ? "▶ " + formatDuration(it.durationMs) : "");
        info.setText(DateFormat.getDateInstance(DateFormat.MEDIUM).format(new Date(it.dateSec * 1000L))
                + "  ·  " + Formatter.formatShortFileSize(this, it.size)
                + "\nTap to open");
        image.setImageBitmap(null);
        muteBtn.setVisibility(it.video ? View.VISIBLE : View.GONE);
        if (it.video) startVideo(it.uri);

        final int token = ++loadToken;
        final Uri uri = it.uri;
        exec.execute(() -> {
            Bitmap bmp = null;
            try {
                bmp = getContentResolver().loadThumbnail(uri, new Size(1080, 1440), null);
            } catch (Exception ignored) {
            }
            final Bitmap result = bmp;
            main.post(() -> {
                if (token != loadToken) return;
                if (result != null) image.setImageBitmap(result);
                else info.setText(info.getText() + "\n(no preview)");
            });
        });
    }

    private void resetCard() {
        card.animate().cancel();
        card.setTranslationX(0);
        card.setRotation(0);
        card.setAlpha(1f);
        stamp.setAlpha(0f);
        animating = false;
    }

    private void updateStatus() {
        int left = Math.max(0, items.size() - index);
        long bytes = 0;
        for (Item b : binned) bytes += b.size;
        status.setText(left + " left to review");
        if (binned.isEmpty()) {
            binNowBtn.setVisibility(View.GONE);
        } else {
            binNowBtn.setVisibility(View.VISIBLE);
            binNowBtn.setText("Bin " + binned.size() + " (" + Formatter.formatShortFileSize(this, bytes) + ")");
        }
        undoBtn.setEnabled(!history.isEmpty());
        undoBtn.setAlpha(history.isEmpty() ? 0.4f : 1f);
    }

    private void setControlsEnabled(boolean on) {
        deleteBtn.setEnabled(on);
        keepBtn.setEnabled(on);
        deleteBtn.setAlpha(on ? 1f : 0.4f);
        keepBtn.setAlpha(on ? 1f : 0.4f);
    }

    private void showMessage(String text, String buttonText, View.OnClickListener onClick) {
        stopVideo();
        card.setVisibility(View.GONE);
        message.setVisibility(View.VISIBLE);
        message.setText(text);
        if (buttonText != null) {
            actionBtn.setVisibility(View.VISIBLE);
            actionBtn.setText(buttonText);
            actionBtn.setOnClickListener(onClick);
        } else {
            actionBtn.setVisibility(View.GONE);
        }
    }

    // ---------------------------------------------------------------- decisions

    private void fling(boolean keep) {
        if (animating || index >= items.size()) return;
        animating = true;
        if (player != null) {
            try { player.pause(); } catch (Exception ignored) { }
        }
        setStamp(keep);
        stamp.setAlpha(1f);
        float target = (keep ? 1 : -1) * cardHost.getWidth() * 1.4f;
        card.animate().translationX(target).rotation(keep ? 18 : -18).alpha(0.6f)
                .setDuration(180)
                .withEndAction(() -> decide(keep))
                .start();
    }

    private void decide(boolean keep) {
        if (index >= items.size()) return;
        Item it = items.get(index);
        if (keep) {
            kept.add(String.valueOf(it.id));
            saveKept();
        } else {
            binned.add(it);
        }
        history.push(new Decision(it, !keep));
        index++;
        showCurrent();
    }

    private void undo() {
        if (history.isEmpty() || animating) return;
        Decision d = history.pop();
        if (d.binned) {
            binned.remove(d.item);
        } else {
            kept.remove(String.valueOf(d.item.id));
            saveKept();
        }
        index = Math.max(0, index - 1);
        showCurrent();
    }

    private void saveKept() {
        prefs.edit().putStringSet(PREF_KEPT, new HashSet<>(kept)).apply();
    }

    private void resetKept() {
        kept.clear();
        saveKept();
        loadMedia();
    }

    private void binNow() {
        if (binned.isEmpty()) return;
        long bytes = 0;
        for (Item b : binned) bytes += b.size;
        String size = Formatter.formatShortFileSize(this, bytes);
        new AlertDialog.Builder(this)
                .setTitle(binned.size() + " item(s), " + size)
                .setItems(new CharSequence[]{
                        "Delete permanently (frees " + size + " now)",
                        "Move to bin (restorable for 30 days, space freed later)"
                }, (d, which) -> {
                    List<Uri> uris = new ArrayList<>();
                    for (Item b : binned) uris.add(b.uri);
                    if (which == 0) requestDelete(uris);
                    else requestTrash(uris);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void requestTrash(List<Uri> uris) {
        try {
            PendingIntent pi = MediaStore.createTrashRequest(getContentResolver(), uris, true);
            startIntentSenderForResult(pi.getIntentSender(), REQ_TRASH, null, 0, 0, 0);
        } catch (IntentSender.SendIntentException | RuntimeException e) {
            Toast.makeText(this, "Couldn't bin items: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void requestDelete(List<Uri> uris) {
        try {
            PendingIntent pi = MediaStore.createDeleteRequest(getContentResolver(), uris);
            startIntentSenderForResult(pi.getIntentSender(), REQ_DELETE, null, 0, 0, 0);
        } catch (IntentSender.SendIntentException | RuntimeException e) {
            Toast.makeText(this, "Couldn't delete items: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    /** Permanently deletes photos/videos already sitting in the Android bin, freeing their space. */
    private void emptyBin() {
        exec.execute(() -> {
            List<Uri> uris = new ArrayList<>();
            long total = 0;
            Bundle args = new Bundle();
            args.putString(ContentResolver.QUERY_ARG_SQL_SELECTION,
                    MediaStore.Files.FileColumns.MEDIA_TYPE + " IN ("
                            + MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE + ","
                            + MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO + ")");
            args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_ONLY);
            String[] cols = {MediaStore.Files.FileColumns._ID, MediaStore.Files.FileColumns.MEDIA_TYPE,
                    MediaStore.MediaColumns.SIZE};
            try (Cursor c = getContentResolver().query(MediaStore.Files.getContentUri("external"), cols, args, null)) {
                if (c != null) {
                    while (c.moveToNext()) {
                        boolean video = c.getInt(1) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO;
                        uris.add(ContentUris.withAppendedId(video
                                ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                                : MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0)));
                        total += c.getLong(2);
                    }
                }
            } catch (Exception ignored) {
            }
            final long bytes = total;
            main.post(() -> {
                if (uris.isEmpty()) {
                    Toast.makeText(this, "The bin is already empty.", Toast.LENGTH_SHORT).show();
                    return;
                }
                new AlertDialog.Builder(this)
                        .setTitle("Empty the bin?")
                        .setMessage(uris.size() + " photo(s)/video(s) in the bin will be deleted forever, freeing "
                                + Formatter.formatShortFileSize(this, bytes) + ".")
                        .setPositiveButton("Delete forever", (d, w) -> requestDelete(uris))
                        .setNegativeButton("Cancel", null)
                        .show();
            });
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_TRASH && requestCode != REQ_DELETE) return;
        if (resultCode == RESULT_OK) {
            Toast.makeText(this, requestCode == REQ_DELETE
                    ? "Deleted permanently. Storage freed."
                    : "Moved to the bin. Use \"Empty bin\" to free the space now.", Toast.LENGTH_LONG).show();
            loadMedia();
        } else {
            Toast.makeText(this, "Nothing was changed.", Toast.LENGTH_SHORT).show();
        }
    }

    private void openCurrent() {
        if (index >= items.size()) return;
        Item it = items.get(index);
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(it.uri, it.video ? "video/*" : "image/*");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(i);
        } catch (Exception e) {
            Toast.makeText(this, "No app found to open this.", Toast.LENGTH_SHORT).show();
        }
    }

    // ---------------------------------------------------------------- UI building

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void loadFonts() {
        try {
            fontMedium = Typeface.createFromAsset(getAssets(), "fonts/jakarta_medium.ttf");
            fontBold = Typeface.createFromAsset(getAssets(), "fonts/jakarta_bold.ttf");
            fontXBold = Typeface.createFromAsset(getAssets(), "fonts/jakarta_extrabold.ttf");
        } catch (RuntimeException e) {
            fontMedium = Typeface.DEFAULT;
            fontBold = Typeface.DEFAULT_BOLD;
            fontXBold = Typeface.DEFAULT_BOLD;
        }
    }

    private GradientDrawable rounded(int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private GradientDrawable outlined(int fill, int stroke, float radiusDp) {
        GradientDrawable g = rounded(fill, radiusDp);
        g.setStroke(dp(1.5f), stroke);
        return g;
    }

    private TextView label(String text, Typeface font, float size, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTypeface(font);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setIncludeFontPadding(false);
        return t;
    }

    private Button makeButton(String text, int color) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(14);
        b.setTypeface(fontBold);
        b.setLetterSpacing(0.01f);
        b.setBackground(rounded(color, 22));
        b.setStateListAnimator(null);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(16), dp(10), dp(16), dp(10));
        return b;
    }

    /** Big round action button (Bin / Undo / Keep). */
    private Button circleButton(String symbol, int symbolColor, float sizeSp) {
        Button b = new Button(this);
        b.setText(symbol);
        b.setTextColor(symbolColor);
        b.setTextSize(sizeSp);
        b.setTypeface(fontBold);
        b.setIncludeFontPadding(false);
        b.setPadding(0, 0, 0, 0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(SURFACE);
        g.setStroke(dp(2), Color.argb(90, Color.red(symbolColor), Color.green(symbolColor), Color.blue(symbolColor)));
        b.setBackground(g);
        b.setElevation(dp(4));
        return b;
    }

    private void setStamp(boolean keep) {
        int c = keep ? GREEN : RED;
        stamp.setText(keep ? "KEEP" : "BIN");
        stamp.setTextColor(c);
        stamp.setBackground(outlined(Color.argb(60, 0, 0, 0), c, 14));
        stamp.setRotation(keep ? -12 : 12);
    }

    private void buildUi() {
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{BG_TOP, BG_BOTTOM}));
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
            v.setPadding(bars.left + dp(18), bars.top + dp(14), bars.right + dp(18), bars.bottom + dp(18));
            return insets;
        });

        // ---- Header: icon + title + status, then action pills
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        ImageView logo = new ImageView(this);
        logo.setImageResource(R.mipmap.ic_launcher);
        logo.setBackground(rounded(ACCENT, 12));
        logo.setClipToOutline(true);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(dp(40), dp(40));
        logoLp.rightMargin = dp(12);
        top.addView(logo, logoLp);

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView title = label("SwipeClean", fontXBold, 22, TEXT);
        title.setLetterSpacing(-0.01f);
        status = label("", fontMedium, 13, GREY);
        status.setPadding(0, dp(4), 0, 0);
        titles.addView(title);
        titles.addView(status);
        top.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        emptyBinBtn = makeButton("Empty bin", Color.TRANSPARENT);
        emptyBinBtn.setBackground(outlined(Color.TRANSPARENT, OUTLINE, 22));
        emptyBinBtn.setTextColor(GREY);
        emptyBinBtn.setOnClickListener(v -> emptyBin());
        LinearLayout.LayoutParams ebLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ebLp.rightMargin = dp(8);
        top.addView(emptyBinBtn, ebLp);
        binNowBtn = makeButton("Bin", RED);
        binNowBtn.setOnClickListener(v -> binNow());
        top.addView(binNowBtn);
        root.addView(top);

        // ---- Card area
        cardHost = new FrameLayout(this);
        cardHost.setClipChildren(false);
        LinearLayout.LayoutParams hostLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        hostLp.topMargin = dp(18);
        hostLp.bottomMargin = dp(20);
        root.addView(cardHost, hostLp);

        card = new FrameLayout(this);
        card.setBackground(outlined(CARD_BG, Color.argb(40, 255, 255, 255), 28));
        card.setClipToOutline(true);
        card.setElevation(dp(10));
        cardHost.addView(card, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        image = new ImageView(this);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        card.addView(image, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        videoView = new TextureView(this);
        videoView.setAlpha(0f); // shown once the first frame is drawn
        videoView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                videoSurface = new Surface(st);
                if (pendingVideo != null) {
                    Uri u = pendingVideo;
                    pendingVideo = null;
                    startVideo(u);
                }
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
                if (player != null) fitVideo(player.getVideoWidth(), player.getVideoHeight());
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                stopVideo();
                if (videoSurface != null) videoSurface.release();
                videoSurface = null;
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture st) { }
        });
        card.addView(videoView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        info = label("", fontBold, 15, Color.WHITE);
        info.setLineSpacing(dp(4), 1f);
        info.setPadding(dp(20), dp(40), dp(20), dp(20));
        info.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                new int[]{Color.argb(210, 8, 8, 16), Color.argb(0, 8, 8, 16)}));
        card.addView(info, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        muteBtn = label("🔇", fontMedium, 18, Color.WHITE);
        muteBtn.setPadding(dp(12), dp(8), dp(12), dp(8));
        muteBtn.setBackground(rounded(Color.argb(150, 8, 8, 16), 20));
        muteBtn.setVisibility(View.GONE);
        muteBtn.setOnClickListener(v -> {
            muted = !muted;
            muteBtn.setText(muted ? "🔇" : "🔊");
            if (player != null) {
                float vol = muted ? 0f : 1f;
                try { player.setVolume(vol, vol); } catch (Exception ignored) { }
            }
        });
        FrameLayout.LayoutParams muteLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
        muteLp.setMargins(dp(14), dp(14), dp(14), dp(14));
        card.addView(muteBtn, muteLp);

        badge = label("", fontBold, 13, Color.WHITE);
        badge.setPadding(dp(12), dp(8), dp(12), dp(8));
        badge.setBackground(rounded(Color.argb(150, 8, 8, 16), 20));
        FrameLayout.LayoutParams badgeLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
        badgeLp.setMargins(dp(14), dp(14), dp(14), dp(14));
        card.addView(badge, badgeLp);

        stamp = label("", fontXBold, 36, GREEN);
        stamp.setLetterSpacing(0.08f);
        stamp.setPadding(dp(18), dp(8), dp(18), dp(10));
        stamp.setAlpha(0f);
        card.addView(stamp, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        // ---- Message panel (loading / done / permission)
        LinearLayout msgBox = new LinearLayout(this);
        msgBox.setOrientation(LinearLayout.VERTICAL);
        msgBox.setGravity(Gravity.CENTER);
        ImageView msgLogo = new ImageView(this);
        msgLogo.setImageResource(R.mipmap.ic_launcher);
        msgLogo.setBackground(rounded(ACCENT, 28));
        msgLogo.setClipToOutline(true);
        msgBox.addView(msgLogo, new LinearLayout.LayoutParams(dp(96), dp(96)));
        message = label("", fontBold, 18, TEXT);
        message.setGravity(Gravity.CENTER);
        message.setLineSpacing(dp(4), 1f);
        message.setPadding(dp(28), dp(24), dp(28), dp(24));
        msgBox.addView(message);
        actionBtn = makeButton("", ACCENT);
        actionBtn.setPadding(dp(22), dp(12), dp(22), dp(12));
        actionBtn.setVisibility(View.GONE);
        msgBox.addView(actionBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        cardHost.addView(msgBox, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        attachSwipe();

        // ---- Bottom: round Bin / Undo / Keep buttons with captions
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setGravity(Gravity.CENTER);
        deleteBtn = circleButton("✕", RED, 26);
        undoBtn = circleButton("↶", GREY, 22);
        keepBtn = circleButton("✓", GREEN, 28);
        deleteBtn.setOnClickListener(v -> fling(false));
        undoBtn.setOnClickListener(v -> undo());
        keepBtn.setOnClickListener(v -> fling(true));
        bottom.addView(withCaption(deleteBtn, "Bin", 70));
        bottom.addView(withCaption(undoBtn, "Undo", 54));
        bottom.addView(withCaption(keepBtn, "Keep", 70));
        root.addView(bottom);

        setContentView(root);
        updateStatus();
    }

    private View withCaption(Button button, String caption, int sizeDp) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setClipChildren(false);
        col.setPadding(dp(14), dp(4), dp(14), 0);
        col.addView(button, new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)));
        TextView t = label(caption, fontMedium, 12, GREY);
        t.setPadding(0, dp(8), 0, 0);
        col.addView(t);
        return col;
    }

    private void attachSwipe() {
        card.setOnTouchListener(new View.OnTouchListener() {
            float downX, downY;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                if (animating) return true;
                float threshold = v.getWidth() * 0.28f;
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = e.getRawX();
                        downY = e.getRawY();
                        v.animate().cancel();
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        float dx = e.getRawX() - downX;
                        v.setTranslationX(dx);
                        v.setRotation(dx / 25f);
                        setStamp(dx > 0);
                        stamp.setAlpha(Math.min(1f, Math.abs(dx) / threshold));
                        return true;
                    }
                    case MotionEvent.ACTION_UP: {
                        float dx = e.getRawX() - downX;
                        float dy = e.getRawY() - downY;
                        if (Math.abs(dx) < dp(8) && Math.abs(dy) < dp(8)) {
                            v.setTranslationX(0);
                            v.setRotation(0);
                            stamp.setAlpha(0f);
                            openCurrent();
                        } else if (dx > threshold) {
                            fling(true);
                        } else if (dx < -threshold) {
                            fling(false);
                        } else {
                            springBack(v);
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_CANCEL:
                        springBack(v);
                        return true;
                }
                return false;
            }
        });
    }

    private void springBack(View v) {
        v.animate().translationX(0).rotation(0).setDuration(160).start();
        stamp.animate().alpha(0f).setDuration(160).start();
    }

    // ---------------------------------------------------------------- video

    private void startVideo(Uri uri) {
        stopVideo();
        if (videoSurface == null) {
            pendingVideo = uri; // surface not ready yet; start when it is
            return;
        }
        final int token = ++videoToken;
        MediaPlayer mp = new MediaPlayer();
        player = mp;
        try {
            mp.setDataSource(this, uri);
            mp.setSurface(videoSurface);
            mp.setLooping(true);
            float vol = muted ? 0f : 1f;
            mp.setVolume(vol, vol);
            mp.setOnPreparedListener(p -> {
                if (token != videoToken || player != p) return;
                fitVideo(p.getVideoWidth(), p.getVideoHeight());
                p.start();
            });
            mp.setOnVideoSizeChangedListener((p, w, h) -> {
                if (token == videoToken) fitVideo(w, h);
            });
            mp.setOnInfoListener((p, what, extra) -> {
                if (token == videoToken && what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                    videoView.setAlpha(1f);
                }
                return false;
            });
            mp.setOnErrorListener((p, what, extra) -> {
                if (token == videoToken) stopVideo();
                return true;
            });
            mp.prepareAsync();
        } catch (Exception e) {
            stopVideo();
        }
    }

    private void stopVideo() {
        videoToken++;
        pendingVideo = null;
        if (player != null) {
            try { player.release(); } catch (Exception ignored) { }
            player = null;
        }
        if (videoView != null) videoView.setAlpha(0f);
    }

    /** Letterbox the video inside the card (TextureView stretches by default). */
    private void fitVideo(int vw, int vh) {
        int w = videoView.getWidth(), h = videoView.getHeight();
        if (vw <= 0 || vh <= 0 || w <= 0 || h <= 0) return;
        float scale = Math.min((float) w / vw, (float) h / vh);
        Matrix m = new Matrix();
        m.setScale(vw * scale / w, vh * scale / h, w / 2f, h / 2f);
        videoView.setTransform(m);
    }

    private static String formatDuration(long ms) {
        long s = ms / 1000;
        if (s >= 3600) return String.format(Locale.US, "%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60);
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }
}
