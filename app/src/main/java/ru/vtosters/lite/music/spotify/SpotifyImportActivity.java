package ru.vtosters.lite.music.spotify;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.browser.customtabs.CustomTabsIntent;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.view.ViewCompat;

import com.facebook.drawee.generic.GenericDraweeHierarchy;
import com.facebook.drawee.generic.RoundingParams;
import com.facebook.drawee.view.SimpleDraweeView;
import com.vk.api.sdk.exceptions.VKApiExecutionException;
import com.vk.dto.music.MusicTrack;
import com.vk.dto.music.Playlist;

import java.io.File;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;

import ru.vtosters.hooks.other.Preferences;
import ru.vtosters.hooks.other.ThemesUtils;
import ru.vtosters.lite.core.flags.FeatureFlags;
import ru.vtosters.lite.core.log.VtLog;
import ru.vtosters.lite.core.net.CaptchaChallenge;
import ru.vtosters.lite.core.net.RateLimiter;
import ru.vtosters.lite.utils.AccountManagerUtils;
import ru.vtosters.lite.utils.AndroidUtils;
import ru.vtosters.lite.utils.CaptchaImageLoader;

public class SpotifyImportActivity extends AppCompatActivity {
    private static final String TAG = "VKataxaImport";
    private static final int REQ_CSV = 7101;
    private static final int REQ_STORAGE = 7102;
    private static final int REQ_TREE = 7103;
    private static final String PREF_LOCAL_TREE = "music_local_tree";

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat dateFormat = new SimpleDateFormat("dd.MM HH:mm", Locale.getDefault());

    private LinearLayout content;
    private LinearLayout footer;
    private ProgressBar progress;
    private TextView status;
    private LinearLayout pausedJobs;
    private TextView pausedCount;
    private TextView localFolder;
    private TextView cancelButton;
    private boolean running;
    private boolean resuming;
    private Future<?> currentTask;
    private volatile boolean cancelRequested;
    private boolean destroyed;
    private String pendingCsvKey;
    private String pendingCsvName;

    @Override
    protected void onCreate(Bundle bundle) {
        super.onCreate(bundle);
        getWindow().setStatusBarColor(ThemesUtils.getBackgroundContent());
        getWindow().setNavigationBarColor(ThemesUtils.getBackgroundContent());
        buildUi();
        renderImportOptions();
    }

    @Override
    protected void onResume() {
        super.onResume();
        updatePausedJobs();
        updateLocalFolder();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_TREE) {
            if (resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
                Uri tree = data.getData();
                int flags = data.getFlags()
                        & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                try {
                    getContentResolver().takePersistableUriPermission(tree,
                            flags != 0 ? flags : Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Throwable ignored) {
                }
                Preferences.getPreferences().edit().putString(PREF_LOCAL_TREE, tree.toString()).apply();
                updateLocalFolder();
                scanLocalMusic();
            }
            return;
        }
        if (requestCode != REQ_CSV || resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
            pendingCsvKey = null;
            pendingCsvName = null;
            return;
        }

        Uri uri = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Throwable ignored) {
        }
        String source = uri.toString();
        String fileName = displayName(uri);
        String key = pendingCsvKey;
        String name = pendingCsvName;
        pendingCsvKey = null;
        pendingCsvName = null;

        running = true;
        showProgress("Читаем CSV...");
        executeIfActive(() -> {
            try (InputStream input = getContentResolver().openInputStream(uri)) {
                if (input == null) {
                    throw new IllegalStateException("Не удалось открыть CSV");
                }
                CsvPlaylistParser.Result parsed = CsvPlaylistParser.parse(fileName, input);
                postToUi(() -> handleCsvParsed(parsed, key, name, source));
            } catch (Throwable error) {
                postToUi(() -> {
                    running = false;
                    hideProgress();
                    Toast.makeText(this, "Ошибка CSV: " + message(error), Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_STORAGE) {
            return;
        }
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            scanLocalMusic();
        } else {
            Toast.makeText(this, "Нужен доступ к файлам, чтобы найти музыку", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        main.removeCallbacksAndMessages(null);
        executor.shutdownNow();
        super.onDestroy();
    }

    private boolean isUiActive() {
        return !destroyed && !isFinishing() && !isDestroyed();
    }

    private boolean executeIfActive(Runnable task) {
        if (!isUiActive() || executor.isShutdown()) {
            return false;
        }
        try {
            executor.execute(task);
            return true;
        } catch (RejectedExecutionException rejected) {
            VtLog.w(TAG, "executor rejected task", rejected);
            return false;
        }
    }

    private Future<?> submitIfActive(Runnable task) {
        if (!isUiActive() || executor.isShutdown()) {
            return null;
        }
        try {
            return executor.submit(task);
        } catch (RejectedExecutionException rejected) {
            VtLog.w(TAG, "executor rejected task", rejected);
            return null;
        }
    }

    private void postToUi(Runnable action) {
        main.post(() -> {
            if (!isUiActive()) {
                return;
            }
            action.run();
        });
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(background());
        setContentView(root);

        LinearLayout toolbar = new LinearLayout(this);
        toolbar.setOrientation(LinearLayout.HORIZONTAL);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.setPadding(dp(14), dp(8), dp(14), dp(8));
        root.addView(toolbar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        TextView back = text("‹", 34, text(), true);
        back.setGravity(Gravity.CENTER);
        back.setMinWidth(dp(48));
        back.setMinHeight(dp(48));
        back.setContentDescription("Назад");
        applySelectableBackground(back);
        back.setOnClickListener(v -> finish());
        toolbar.addView(back);

        TextView title = text("Импорт музыки", 20, text(), true);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        toolbar.addView(title);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
        ));

        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(0, dp(4), 0, dp(24));
        scroll.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.VERTICAL);
        footer.setPadding(dp(16), dp(10), dp(16), dp(12));
        footer.setBackgroundColor(background());
        footer.setVisibility(View.GONE);
        root.addView(footer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(1000);
        if (progress.getProgressDrawable() != null) {
            progress.getProgressDrawable().setColorFilter(accent(), android.graphics.PorterDuff.Mode.SRC_IN);
        }
        footer.addView(progress, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(4)
        ));

        status = text("", 12, secondaryText(), false);
        status.setPadding(0, dp(8), 0, 0);
        footer.addView(status);

        cancelButton = text("Отмена", 12, accent(), true);
        cancelButton.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        cancelButton.setMinHeight(dp(48));
        applySelectableBackground(cancelButton);
        cancelButton.setVisibility(View.GONE);
        cancelButton.setOnClickListener(v -> cancelImport());
        footer.addView(cancelButton);
    }

    private void addImportSettings() {
        boolean csvEnabled = FeatureFlags.isEnabled(FeatureFlags.Flag.SPOTIFY_CSV_SYNC);
        pausedJobs = settingsRow("Продолжить импорт", "", this::showPausedJobs);
        pausedCount = (TextView) pausedJobs.getChildAt(1);
        pausedJobs.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(withAlpha(text(), 24)),
                rounded(withAlpha(accent(), 22), withAlpha(accent(), 52), 12), null));
        addPanel(pausedJobs, 8);
        updatePausedJobs();

        addSection("Источники");
        if (csvEnabled) {
            LinearLayout csv = sourcePanel("CSV-плейлист", "Подходит файл из Exportify");
            addSourceAction(csv, "Выбрать CSV", () -> pickCsv(null, null));
            addPanel(csv, 0);
        }

        LinearLayout local = sourcePanel("Локальные файлы", null);
        localFolder = addSourceDetail(local, "");
        updateLocalFolder();
        addSourceAction(local, "Найти треки в VK", this::startLocalImport);
        local.addView(textAction("Изменить папку", this::showLocalFolderOptions));
        addPanel(local, csvEnabled ? 8 : 0);

        if (csvEnabled) {
            addCsvLinks();
        }

        addSection("Параметры");
        LinearLayout budget = settingsRow("Лимит добавлений", "", null);
        TextView value = (TextView) budget.getChildAt(1);
        value.setText(VkPlaylistApi.getAddBudgetPerHour() + " треков в час");
        applySelectableBackground(budget);
        budget.setOnClickListener(v -> { if (!isBusy()) showBudgetDialog(value); });
        content.addView(budget);
    }

    private LinearLayout sourcePanel(String title, String detail) {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPaddingRelative(dp(14), dp(12), dp(14), dp(8));
        panel.setBackground(rounded(withAlpha(text(), 12), withAlpha(text(), 22), 12));
        panel.addView(text(title, 17, text(), true));
        if (detail != null) {
            addSourceDetail(panel, detail);
        }
        return panel;
    }

    private TextView addSourceDetail(LinearLayout panel, String detail) {
        TextView subtitle = text(detail, 13, secondaryText(), false);
        subtitle.setPadding(0, dp(3), 0, 0);
        panel.addView(subtitle);
        return subtitle;
    }

    private void addSourceAction(LinearLayout panel, String label, Runnable action) {
        TextView control = button(label);
        control.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(10);
        panel.addView(control, params);
    }

    private void addPanel(View panel, int topMargin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMargins(dp(16), dp(topMargin), dp(16), 0);
        content.addView(panel, params);
    }

    private TextView textAction(String label, Runnable action) {
        TextView control = text(label, 14, text(), true);
        control.setGravity(Gravity.CENTER);
        control.setMinWidth(dp(48));
        control.setMinHeight(dp(48));
        control.setPaddingRelative(dp(8), dp(6), dp(8), dp(6));
        applySelectableBackground(control);
        control.setOnClickListener(v -> action.run());
        return control;
    }

    private void addCsvLinks() {
        List<SpotifySyncStore.Entry> entries = SpotifySyncStore.all(this);
        boolean hasCsv = false;
        for (SpotifySyncStore.Entry entry : entries) {
            if (entry.spotifyId != null && entry.spotifyId.startsWith("csv:") && entry.valid()) {
                if (!hasCsv) {
                    addSection("Связанные плейлисты");
                    hasCsv = true;
                }
                addPanel(csvRow(entry), 6);
            }
        }
    }

    private void addSection(String title) {
        TextView heading = text(title, 14, accent(), true);
        heading.setPaddingRelative(dp(16), dp(16), dp(16), dp(6));
        ViewCompat.setAccessibilityHeading(heading, true);
        content.addView(heading);
    }

    private LinearLayout settingsRow(String title, String summary, Runnable action) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(56));
        row.setPaddingRelative(dp(16), dp(10), dp(16), dp(10));
        row.addView(text(title, 16, text(), false));
        TextView subtitle = text(summary, 13, secondaryText(), false);
        subtitle.setPadding(0, dp(2), 0, 0);
        row.addView(subtitle);
        if (action != null) {
            applySelectableBackground(row);
            row.setOnClickListener(v -> action.run());
        }
        return row;
    }

    private void applySelectableBackground(View view) {
        TypedValue background = new TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground, background, true)) {
            view.setBackgroundResource(background.resourceId);
        }
    }

    private AlertDialog.Builder importDialog() {
        int theme = ThemesUtils.isDarkTheme() ? android.R.style.Theme_Material_Dialog_Alert
                : android.R.style.Theme_Material_Light_Dialog_Alert;
        return new AlertDialog.Builder(this, theme);
    }

    private void showBudgetDialog(TextView row) {
        final int[] options = {60, 120, 300, 600};
        String[] labels = {
                "60 в час — безопасно",
                "120 в час",
                "300 в час",
                "600 в час — выше риск капчи/flood"
        };
        int current = VkPlaylistApi.getAddBudgetPerHour();
        int checked = -1;
        for (int i = 0; i < options.length; i++) {
            if (options[i] == current) {
                checked = i;
            }
        }
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(dp(24), dp(20), dp(24), dp(8));
        header.addView(text("Лимит добавлений в час", 20, text(), true));
        TextView note = text("Это предохранитель приложения от капчи и flood control VK. "
                + "Лимит применяется к следующим добавлениям; реальные ограничения VK от него не зависят.",
                12, secondaryText(), false);
        note.setPadding(0, dp(6), 0, 0);
        header.addView(note);
        importDialog()
                .setCustomTitle(header)
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    VkPlaylistApi.setAddBudgetPerHour(options[which]);
                    row.setText(options[which] + " треков в час");
                    dialog.dismiss();
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void startLocalImport() {
        if (isBusy()) {
            Toast.makeText(this, "Дождитесь завершения операции", Toast.LENGTH_SHORT).show();
            return;
        }
        boolean hasTree = !Preferences.getString(PREF_LOCAL_TREE).isEmpty();
        if (!hasTree && ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(
                    this,
                    new String[]{Manifest.permission.READ_EXTERNAL_STORAGE},
                    REQ_STORAGE
            );
            return;
        }
        scanLocalMusic();
    }

    private void scanLocalMusic() {
        if (isBusy()) {
            return;
        }
        String tree = Preferences.getString(PREF_LOCAL_TREE);
        running = true;
        showProgress("Ищем аудиофайлы...");

        executeIfActive(() -> {
            try {
                List<SpotifyTrack> tracks;
                String source = tree.isEmpty() ? "media" : tree;
                String label;
                if (!tree.isEmpty()) {
                    Uri uri = Uri.parse(tree);
                    tracks = LocalMusicScanner.scanTree(this, uri);
                    label = folderName(uri);
                } else {
                    File folder = LocalMusicScanner.defaultFolder();
                    tracks = LocalMusicScanner.scan(this, folder);
                    label = "Music/ и Download/";
                }
                postToUi(() -> {
                    if (tracks.isEmpty()) {
                        running = false;
                        hideProgress();
                        Toast.makeText(this, "В " + label + " нет аудиофайлов", Toast.LENGTH_LONG).show();
                        return;
                    }
                    hideProgress();
                    if (FeatureFlags.isEnabled(FeatureFlags.Flag.IMPORT_UI)) {
                        showLocalTrackSelection(tracks, source, label);
                    } else {
                        showLocalImportDialog(tracks, source, label);
                    }
                });
            } catch (Throwable error) {
                postToUi(() -> {
                    running = false;
                    hideProgress();
                    Toast.makeText(this, "Ошибка сканирования: " + message(error), Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    // IMP-3: dry-run selection/filter before local import; nothing is added until the target dialog.
    private void showLocalTrackSelection(List<SpotifyTrack> tracks, String source, String label) {
        showLocalTrackSelection(tracks, source, label, null);
    }

    private void showLocalTrackSelection(List<SpotifyTrack> tracks, String source, String label,
                                         ImportProgressDb.PausedJob resumeJob) {
        AlertDialog.Builder picker = importDialog();
        Context dialogContext = picker.getContext();
        final boolean[] selected = new boolean[tracks.size()];
        final List<Integer> visible = new ArrayList<>();
        for (int i = 0; i < tracks.size(); i++) {
            visible.add(i);
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(16), dp(16), dp(8));
        root.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                Math.round(getResources().getDisplayMetrics().heightPixels * 0.7f)));

        EditText filter = new EditText(dialogContext);
        filter.setSingleLine(true);
        filter.setHint("Фильтр: исполнитель или название");
        filter.setInputType(InputType.TYPE_CLASS_TEXT);
        filter.setTextColor(text());
        filter.setHintTextColor(secondaryText());
        root.addView(filter, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        ListView list = new ListView(dialogContext);
        root.addView(list, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        Button all = new Button(dialogContext);
        all.setAllCaps(false);
        all.setText("Все");
        Button none = new Button(dialogContext);
        none.setAllCaps(false);
        none.setText("Ничего");
        Button next = new Button(dialogContext);
        next.setAllCaps(false);
        next.setText("Далее (0)");

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.addView(all, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        buttons.addView(none, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        buttons.addView(next, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1.4f));
        root.addView(buttons, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        Runnable updateNext = () -> {
            int count = 0;
            for (boolean value : selected) {
                if (value) {
                    count++;
                }
            }
            next.setText("Далее (" + count + ")");
        };

        final BaseAdapter adapter = new BaseAdapter() {
            @Override
            public int getCount() {
                return visible.size();
            }

            @Override
            public Object getItem(int position) {
                return tracks.get(visible.get(position));
            }

            @Override
            public long getItemId(int position) {
                return visible.get(position);
            }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                CheckBox view = convertView instanceof CheckBox
                        ? (CheckBox) convertView : new CheckBox(dialogContext);
                int index = visible.get(position);
                SpotifyTrack track = tracks.get(index);
                view.setOnCheckedChangeListener(null);
                view.setText(track.artist + " — " + track.title + " · "
                        + formatDuration(track.durationSeconds()));
                view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                view.setTextColor(text());
                view.setChecked(selected[index]);
                view.setOnCheckedChangeListener((button, checked) -> {
                    selected[index] = checked;
                    updateNext.run();
                });
                return view;
            }
        };
        list.setAdapter(adapter);

        Runnable rebuild = () -> {
            String query = filter.getText().toString().trim().toLowerCase(Locale.ROOT);
            visible.clear();
            for (int i = 0; i < tracks.size(); i++) {
                SpotifyTrack track = tracks.get(i);
                String haystack = (track.artist + " " + track.title)
                        .toLowerCase(Locale.ROOT);
                if (query.isEmpty() || haystack.contains(query)) {
                    visible.add(i);
                }
            }
            adapter.notifyDataSetChanged();
        };
        filter.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                rebuild.run();
            }
        });

        all.setOnClickListener(v -> {
            for (int index : visible) {
                selected[index] = true;
            }
            adapter.notifyDataSetChanged();
            updateNext.run();
        });
        none.setOnClickListener(v -> {
            for (int index : visible) {
                selected[index] = false;
            }
            adapter.notifyDataSetChanged();
            updateNext.run();
        });

        AlertDialog dialog = picker
                .setTitle("Выбор треков (" + tracks.size() + ")")
                .setView(root)
                .setNegativeButton("Отмена", (d, which) -> running = false)
                .setOnCancelListener(d -> running = false)
                .show();

        next.setOnClickListener(v -> {
            List<SpotifyTrack> chosen = new ArrayList<>();
            for (int i = 0; i < selected.length; i++) {
                if (selected[i]) {
                    chosen.add(tracks.get(i));
                }
            }
            if (chosen.isEmpty()) {
                Toast.makeText(this, "Ничего не выбрано", Toast.LENGTH_SHORT).show();
                return;
            }
            dialog.dismiss();
            if (resumeJob != null) {
                runLocalImport(chosen, true, resumeJob.ownerId, resumeJob.playlistId,
                        source, true);
            } else {
                showLocalImportDialog(chosen, source, label + " · выбрано "
                        + chosen.size() + " из " + tracks.size());
            }
        });

        updateNext.run();
        rebuild.run();
    }

    private static String formatDuration(int seconds) {
        int safe = Math.max(0, seconds);
        return String.format(Locale.ROOT, "%d:%02d", safe / 60, safe % 60);
    }

    private void showLocalImportDialog(List<SpotifyTrack> tracks, String source, String label) {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(dp(24), dp(20), dp(24), dp(8));
        header.addView(text("Найдено " + tracks.size() + " аудиофайлов", 20, text(), true));
        TextView summary = text(preview(label, tracks), 12, secondaryText(), false);
        summary.setPadding(0, dp(6), 0, 0);
        header.addView(summary);

        importDialog()
                .setCustomTitle(header)
                .setItems(new String[]{
                        "В «Мою музыку»",
                        "В существующий плейлист",
                        "В новый плейлист"
                }, (d, which) -> {
                    if (which == 0) {
                        runLocalImport(tracks, true, 0, 0, source);
                    } else if (which == 1) {
                        loadLocalPlaylists(tracks, source);
                    } else {
                        showNewLocalPlaylistDialog(tracks, source);
                    }
                })
                .setNegativeButton("Отмена", (d, which) -> running = false)
                .setOnCancelListener(d -> running = false)
                .show();
    }

    private void showLocalFolderOptions() {
        if (isBusy()) {
            return;
        }
        if (Preferences.getString(PREF_LOCAL_TREE).isEmpty()) {
            pickLocalFolder();
            return;
        }
        importDialog()
                .setTitle("Папка с музыкой")
                .setItems(new String[]{"Выбрать папку", "Сбросить выбор"}, (dialog, which) -> {
                    if (which == 0) {
                        pickLocalFolder();
                    } else {
                        resetLocalFolder();
                    }
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void pickLocalFolder() {
        if (isBusy()) {
            Toast.makeText(this, "Дождитесь завершения операции", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        try {
            startActivityForResult(intent, REQ_TREE);
        } catch (Throwable error) {
            Toast.makeText(this, "Не удалось открыть выбор папки: " + message(error), Toast.LENGTH_LONG).show();
        }
    }

    private void resetLocalFolder() {
        if (isBusy()) {
            Toast.makeText(this, "Дождитесь завершения операции", Toast.LENGTH_SHORT).show();
            return;
        }
        Preferences.getPreferences().edit().remove(PREF_LOCAL_TREE).apply();
        updateLocalFolder();
    }

    private void updateLocalFolder() {
        if (localFolder == null) {
            return;
        }
        String tree = Preferences.getString(PREF_LOCAL_TREE);
        localFolder.setText(tree.isEmpty() ? "Music/ и Download/" : folderName(Uri.parse(tree)));
    }

    private static String folderName(Uri tree) {
        try {
            String id = android.provider.DocumentsContract.getTreeDocumentId(tree);
            if (id != null && !id.isEmpty()) {
                id = Uri.decode(id);
                if (id.startsWith("primary:")) {
                    id = id.substring("primary:".length());
                }
                return id;
            }
        } catch (Throwable ignored) {
        }
        String last = tree.getLastPathSegment();
        return last == null ? tree.toString() : Uri.decode(last);
    }

    private static String preview(String source, List<SpotifyTrack> tracks) {
        StringBuilder text = new StringBuilder("Папка: ").append(source);
        if (!tracks.isEmpty()) {
            SpotifyTrack first = tracks.get(0);
            String artist = first.artist == null ? "" : first.artist;
            String title = first.title == null ? "" : first.title;
            text.append("\nПервый: ");
            if (!artist.isEmpty()) {
                text.append(artist).append(" — ");
            }
            text.append(title);
            if (tracks.size() > 1) {
                text.append(" (+").append(tracks.size() - 1).append(")");
            }
        }
        return text.toString();
    }

    private static String csvPreview(String name, List<SpotifyTrack> tracks) {
        StringBuilder text = new StringBuilder("CSV: ").append(name);
        if (!tracks.isEmpty()) {
            SpotifyTrack first = tracks.get(0);
            String artist = first.artist == null ? "" : first.artist;
            String title = first.title == null ? "" : first.title;
            text.append("\nПервый: ");
            if (!artist.isEmpty()) {
                text.append(artist).append(" — ");
            }
            text.append(title);
            if (tracks.size() > 1) {
                text.append(" (+").append(tracks.size() - 1).append(")");
            }
        }
        return text.toString();
    }

    private interface PlaylistChoice {
        void onChoice(int ownerId, int playlistId, String title);
    }

    private void loadLocalPlaylists(List<SpotifyTrack> tracks, String source) {
        loadPlaylistsForTarget((ownerId, playlistId, title) ->
                runLocalImport(tracks, true, ownerId, playlistId, source,
                        FeatureFlags.isEnabled(FeatureFlags.Flag.IMPORT_UI), title));
    }

    private void loadPlaylistsForTarget(PlaylistChoice choice) {
        running = true;
        showProgress("Загружаем плейлисты...");
        executeIfActive(() -> {
            try {
                List<Playlist> playlists = VkPlaylistApi.getUserPlaylists();
                postToUi(() -> {
                    hideProgress();
                    if (playlists.isEmpty()) {
                        running = false;
                        Toast.makeText(this, "Плейлисты не найдены", Toast.LENGTH_LONG).show();
                        return;
                    }
                    String[] titles = new String[playlists.size()];
                    for (int i = 0; i < playlists.size(); i++) {
                        titles[i] = playlists.get(i).g;
                    }
                    importDialog()
                            .setTitle("Куда добавить?")
                            .setItems(titles, (d, which) -> {
                                Playlist playlist = playlists.get(which);
                                int[] ids = parsePlaylistId(playlist.v1());
                                if (ids == null) {
                                    running = false;
                                    Toast.makeText(this, "Некорректный плейлист",
                                            Toast.LENGTH_SHORT).show();
                                    return;
                                }
                                choice.onChoice(ids[0], ids[1], playlist.g);
                            })
                            .setNegativeButton("Отмена", (d, which) -> running = false)
                            .setOnCancelListener(d -> running = false)
                            .show();
                });
            } catch (Throwable error) {
                postToUi(() -> {
                    hideProgress();
                    running = false;
                    showCaptchaOrError(error, () -> loadPlaylistsForTarget(choice));
                });
            }
        });
    }

    private void showNewLocalPlaylistDialog(List<SpotifyTrack> tracks, String source) {
        AlertDialog.Builder dialog = importDialog();
        EditText input = new EditText(dialog.getContext());
        input.setHint("Название плейлиста");
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        dialog
                .setTitle("Новый плейлист")
                .setView(input)
                .setPositiveButton("Создать", (d, which) -> {
                    String name = input.getText().toString().trim();
                    if (name.isEmpty()) {
                        name = "Импорт локальной музыки";
                    }
                    createLocalPlaylist(tracks, name, source);
                })
                .setNegativeButton("Отмена", (d, which) -> running = false)
                .setOnCancelListener(d -> running = false)
                .show();
    }

    private void createLocalPlaylist(List<SpotifyTrack> tracks, String name, String source) {
        running = true;
        showProgress("Создаём плейлист...");
        executeIfActive(() -> {
            try {
                int owner = VkPlaylistApi.currentUserId();
                Playlist playlist = VkPlaylistApi.createPlaylist(
                        owner, name, "Импортировано локально", new ArrayList<>());
                postToUi(() -> {
                    hideProgress();
                    runLocalImport(tracks, true, owner, playlist.a, source,
                            FeatureFlags.isEnabled(FeatureFlags.Flag.IMPORT_UI), name);
                });
            } catch (Throwable error) {
                postToUi(() -> {
                    hideProgress();
                    running = false;
                    showCaptchaOrError(error, () -> createLocalPlaylist(tracks, name, source));
                });
            }
        });
    }

    private static int[] parsePlaylistId(String playlistId) {
        if (playlistId == null) {
            return null;
        }
        int separator = playlistId.indexOf('_');
        if (separator <= 0 || separator == playlistId.length() - 1) {
            return null;
        }
        try {
            return new int[]{
                    Integer.parseInt(playlistId.substring(0, separator)),
                    Integer.parseInt(playlistId.substring(separator + 1))
            };
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void runLocalImport(List<SpotifyTrack> tracks, boolean onlyNew,
                                int targetOwner, int targetPlaylist, String source) {
        // BUG-51: only remember a selection when the selection UI actually offered one.
        runLocalImport(tracks, onlyNew, targetOwner, targetPlaylist, source,
                FeatureFlags.isEnabled(FeatureFlags.Flag.IMPORT_UI));
    }

    private void runLocalImport(List<SpotifyTrack> tracks, boolean onlyNew,
                                int targetOwner, int targetPlaylist, String source,
                                boolean rememberSelection) {
        runLocalImport(tracks, onlyNew, targetOwner, targetPlaylist, source, rememberSelection, null);
    }

    private void runLocalImport(List<SpotifyTrack> tracks, boolean onlyNew,
                                int targetOwner, int targetPlaylist, String source,
                                boolean rememberSelection, String targetName) {
        if (!isUiActive()) {
            running = false;
            VtLog.i(TAG, "local import ignored: activity is not active");
            return;
        }
        cancelRequested = false;
        showImportProgress("Ищем треки в VK...");

        SpotifyImportService.Progress progressCallback = (done, total, message) -> postToUi(() -> {
            if (total > 0) {
                progress.setProgress((int) (1000f * done / total));
            }
            status.setText(message);
        });

        SpotifyImportService.Callback callback = new SpotifyImportService.Callback() {
            @Override
            public void onDone(SpotifyImportService.Result result) {
                postToUi(() -> showImportResult(result, false, targetName));
            }

            @Override
            public void onError(Throwable error) {
                postToUi(() -> {
                    boolean canceled = cancelRequested;
                    cancelRequested = false;
                    running = false;
                    hideProgress();
                    if (canceled) {
                        return;
                    }
                    int owner = targetPlaylist == 0 ? AccountManagerUtils.getUserId() : targetOwner;
                    showCaptchaOrError(error,
                            SpotifyImportService.localJobKey(owner, targetPlaylist, source), tracks.size(),
                            () -> runLocalImport(tracks, onlyNew, targetOwner, targetPlaylist,
                                    source, rememberSelection, targetName));
                });
            }
        };

        currentTask = submitIfActive(() -> SpotifyImportService.importLocalMusic(
                this,
                tracks,
                onlyNew,
                targetOwner,
                targetPlaylist,
                source,
                rememberSelection,
                progressCallback,
                callback
        ));
        if (currentTask == null) {
            running = false;
            hideProgress();
            Toast.makeText(this, "Не удалось запустить импорт, попробуйте ещё раз",
                    Toast.LENGTH_LONG).show();
        }
    }

    private View csvRow(SpotifySyncStore.Entry entry) {
        String summary = "Связано с CSV: " + entry.tracks.size() + " · "
                + dateFormat.format(new Date(entry.lastSync));
        LinearLayout panel = sourcePanel(entry.name, summary);
        LinearLayout actions = new LinearLayout(this);
        actions.setPadding(0, dp(4), 0, 0);
        TextView sync = textAction("Синхронизировать", () -> pickCsv(entry.spotifyId, entry.name));
        actions.addView(sync, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView options = textAction("⋯", () -> showCsvLinkOptions(entry));
        options.setContentDescription("Действия для плейлиста " + entry.name);
        actions.addView(options);
        panel.addView(actions);
        return panel;
    }

    private void showCsvLinkOptions(SpotifySyncStore.Entry entry) {
        if (isBusy()) {
            return;
        }
        importDialog()
                .setTitle(entry.name)
                .setItems(new String[]{"Открыть плейлист", entry.created ? "Удалить плейлист" : "Очистить связь"},
                        (dialog, which) -> {
                            if (which == 0) {
                                openImportTarget(entry.vkOwnerId, entry.vkPlaylistId);
                            } else {
                                confirmDeleteCsv(entry);
                            }
                        })
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void confirmDeleteCsv(SpotifySyncStore.Entry entry) {
        if (!entry.created) {
            // The user picked an existing VK playlist; never delete it together with the CSV link.
            importDialog()
                    .setTitle("Очистить связь с CSV?")
                    .setMessage("Плейлист «" + entry.name
                            + "» останется в VK. Будет удалена только связь с CSV.")
                    .setNegativeButton("Отмена", null)
                    .setPositiveButton("Очистить", (dialog, which) -> forgetCsv(entry))
                    .show();
            return;
        }
        importDialog()
                .setTitle("Удалить плейлист?")
                .setMessage("Плейлист «" + entry.name + "» будет удалён из VK, а связь с CSV — очищена.")
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Удалить", (dialog, which) -> deleteCsv(entry))
                .show();
    }

    private void forgetCsv(SpotifySyncStore.Entry entry) {
        if (isBusy()) {
            Toast.makeText(this, "Дождитесь завершения операции", Toast.LENGTH_SHORT).show();
            return;
        }
        SpotifySyncStore.remove(this, entry.spotifyId);
        Toast.makeText(this, "Связь с CSV очищена, плейлист в VK оставлен",
                Toast.LENGTH_LONG).show();
        afterImport();
    }

    private void deleteCsv(SpotifySyncStore.Entry entry) {
        if (isBusy()) {
            Toast.makeText(this, "Дождитесь завершения операции", Toast.LENGTH_SHORT).show();
            return;
        }

        running = true;
        showProgress("Удаляем плейлист...");
        executeIfActive(() -> {
            try {
                VkPlaylistApi.deletePlaylist(entry.vkOwnerId, entry.vkPlaylistId);
                SpotifySyncStore.remove(this, entry.spotifyId);
                postToUi(() -> {
                    running = false;
                    hideProgress();
                    Toast.makeText(this, "Плейлист удалён", Toast.LENGTH_SHORT).show();
                    afterImport();
                });
            } catch (Throwable error) {
                postToUi(() -> {
                    running = false;
                    hideProgress();
                    Toast.makeText(
                            this,
                            "Не удалось удалить: " + message(error),
                            Toast.LENGTH_LONG
                    ).show();
                });
            }
        });
    }

    private void pickCsv(String key, String name) {
        if (isBusy()) {
            Toast.makeText(this, "Дождитесь завершения операции", Toast.LENGTH_SHORT).show();
            return;
        }
        pendingCsvKey = key;
        pendingCsvName = name;

        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "text/csv",
                "text/comma-separated-values",
                "application/csv",
                "text/plain"
        });
        try {
            startActivityForResult(intent, REQ_CSV);
        } catch (Throwable error) {
            Intent fallback = new Intent(Intent.ACTION_GET_CONTENT);
            fallback.addCategory(Intent.CATEGORY_OPENABLE);
            fallback.setType("*/*");
            startActivityForResult(fallback, REQ_CSV);
        }
    }

    private void handleCsvParsed(CsvPlaylistParser.Result parsed, String key, String name, String source) {
        if (!isUiActive()) {
            running = false;
            return;
        }
        String finalKey = key == null ? "csv:" + parsed.name : key;
        String finalName = name == null ? parsed.name : name;
        // A CSV row from "CSV-плейлисты" syncs to its saved playlist. A newly picked file
        // asks where to import, so an existing playlist can be reused without duplicates.
        SpotifySyncStore.Entry existing = key == null ? null : SpotifySyncStore.get(this, finalKey);
        if (existing != null && existing.valid()) {
            String label = existing.name == null || existing.name.isEmpty()
                    ? finalName : existing.name;
            previewCsv(parsed, finalKey, finalName, source,
                    existing.vkOwnerId, existing.vkPlaylistId, existing.created,
                    "плейлист «" + label + "»");
            return;
        }
        showCsvTargets(parsed, finalKey, finalName, source);
    }

    private void showCsvTargets(CsvPlaylistParser.Result parsed, String finalKey,
                                String finalName, String source) {
        hideProgress();
        running = true;
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(dp(24), dp(20), dp(24), dp(8));
        header.addView(text("Найдено " + parsed.tracks.size() + " треков", 20, text(), true));
        TextView summary = text(csvPreview(finalName, parsed.tracks), 12, secondaryText(), false);
        summary.setPadding(0, dp(6), 0, 0);
        header.addView(summary);

        importDialog()
                .setCustomTitle(header)
                .setItems(new String[]{
                        "В «Мою музыку»",
                        "В существующий плейлист",
                        "В новый плейлист"
                }, (d, which) -> {
                    if (which == 0) {
                        previewCsv(parsed, finalKey, finalName, source,
                                VkPlaylistApi.currentUserId(), 0, false, "«Моя музыка»");
                    } else if (which == 1) {
                        loadCsvPlaylists(parsed, finalKey, finalName, source);
                    } else {
                        showNewCsvPlaylistDialog(parsed, finalKey, finalName, source);
                    }
                })
                .setNegativeButton("Отмена", (d, which) -> running = false)
                .setOnCancelListener(d -> running = false)
                .show();
    }

    private void loadCsvPlaylists(CsvPlaylistParser.Result parsed, String finalKey,
                                  String finalName, String source) {
        loadPlaylistsForTarget((ownerId, playlistId, title) -> {
            String label = title == null || title.isEmpty()
                    ? "выбранный плейлист" : "плейлист «" + title + "»";
            String targetName = TextUtils.isEmpty(title) ? finalName : title;
            previewCsv(parsed, finalKey, targetName, source, ownerId, playlistId, false, label);
        });
    }

    private void showNewCsvPlaylistDialog(CsvPlaylistParser.Result parsed, String finalKey,
                                          String finalName, String source) {
        AlertDialog.Builder dialog = importDialog();
        EditText input = new EditText(dialog.getContext());
        input.setHint("Название плейлиста");
        input.setText(finalName);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        dialog
                .setTitle("Новый плейлист")
                .setView(input)
                .setPositiveButton("Далее", (d, which) -> {
                    String title = input.getText().toString().trim();
                    String targetName = title.isEmpty() ? finalName : title;
                    CsvSyncPlan plan = CsvSyncPlan.compute(parsed.tracks, parsed.snapshot,
                            Collections.emptyMap(), "", Collections.emptyList());
                    confirmCsvImport(parsed, plan, "новый плейлист «" + targetName + "»",
                            "Создать и импортировать",
                            () -> createCsvPlaylist(parsed, finalKey, targetName, source));
                })
                .setNegativeButton("Отмена", (d, which) -> running = false)
                .setOnCancelListener(d -> running = false)
                .show();
    }

    private void createCsvPlaylist(CsvPlaylistParser.Result parsed, String finalKey,
                                   String title, String source) {
        running = true;
        showProgress("Создаём плейлист...");
        executeIfActive(() -> {
            try {
                int owner = VkPlaylistApi.currentUserId();
                Playlist playlist = VkPlaylistApi.createPlaylist(
                        owner, title, "Импортировано из CSV", new ArrayList<>());
                postToUi(() -> {
                    hideProgress();
                    runCsv(parsed, finalKey, title, source, owner, playlist.a, true);
                });
            } catch (Throwable error) {
                postToUi(() -> {
                    hideProgress();
                    running = false;
                    showCaptchaOrError(error,
                            () -> createCsvPlaylist(parsed, finalKey, title, source));
                });
            }
        });
    }

    /**
     * MU-20: show the add-only diff before starting an import. The target playlist is read once;
     * the same track set is re-read by the service for the actual UID de-duplication.
     */
    private void previewCsv(CsvPlaylistParser.Result parsed, String key, String name,
                            String source, int targetOwner, int targetPlaylist,
                            boolean managedTarget, String targetLabel) {
        if (!isUiActive()) {
            running = false;
            return;
        }
        running = true;
        showProgress("Сверяем с VK...");
        boolean submitted = executeIfActive(() -> {
            try {
                List<MusicTrack> target = targetPlaylist == 0
                        ? VkPlaylistApi.getMyMusic()
                        : VkPlaylistApi.getPlaylistTracks(targetOwner, targetPlaylist);
                SpotifySyncStore.Entry entry = SpotifySyncStore.get(this, key);
                boolean sameTarget = entry != null && entry.valid()
                        && entry.vkOwnerId == targetOwner
                        && entry.vkPlaylistId == targetPlaylist;
                Map<String, String> mapping = sameTarget
                        ? entry.tracks : Collections.<String, String>emptyMap();
                CsvSyncPlan plan = CsvSyncPlan.compute(
                        parsed.tracks,
                        parsed.snapshot,
                        mapping,
                        sameTarget ? entry.csvHash : "",
                        target
                );
                postToUi(() -> {
                    hideProgress();
                    if (!isUiActive()) {
                        running = false;
                        return;
                    }
                    running = true;
                    confirmCsvImport(parsed, plan, targetLabel,
                            plan.toAdd == 0 ? "Синхронизировать" : "Импортировать",
                            () -> runCsv(parsed, key, name, source, targetOwner, targetPlaylist,
                                    managedTarget));
                });
            } catch (Throwable error) {
                postToUi(() -> {
                    hideProgress();
                    running = false;
                    showCaptchaOrError(error, key, parsed.tracks.size(),
                            () -> previewCsv(parsed, key, name, source, targetOwner, targetPlaylist,
                                    managedTarget, targetLabel));
                });
            }
        });
        if (!submitted) {
            running = false;
            hideProgress();
        }
    }

    private void confirmCsvImport(CsvPlaylistParser.Result parsed, CsvSyncPlan plan,
                                  String targetLabel, String action, Runnable confirm) {
        String details = "Цель: " + targetLabel
                + "\nК поиску и добавлению в VK: " + plan.toAdd
                + "\nПропустим: " + plan.inTarget() + " уже в цели";
        if (plan.titleInTarget > 0) {
            details += " (по метаданным: " + plan.titleInTarget + ")";
        }
        if (plan.extraInTarget > 0) {
            details += "\nСохраним треки вне CSV: " + plan.extraInTarget;
        }
        if (plan.sameHash) {
            details += "\nФайл совпадает с предыдущим импортом.";
        }
        if (parsed.snapshot != null && parsed.snapshot.hasWarnings()) {
            details += "\n\n" + parsed.snapshot.summary();
        }
        importDialog()
                .setTitle("Подтверждение импорта CSV")
                .setMessage(details)
                .setPositiveButton(action, (dialog, which) -> confirm.run())
                .setNegativeButton("Отмена", (dialog, which) -> running = false)
                .setOnCancelListener(dialog -> running = false)
                .show();
    }

    private void runCsv(CsvPlaylistParser.Result parsed, String finalKey, String finalName,
                        String source, int targetOwner, int targetPlaylist,
                        boolean managedTarget) {
        // MU-20: CSV sync is add-only; mirror removal is a separate explicit feature (MU-23).
        if (parsed.snapshot != null && parsed.snapshot.partial) {
            Toast.makeText(this, "CSV неполный: добавляем найденные треки",
                    Toast.LENGTH_LONG).show();
        }
        running = true;
        cancelRequested = false;
        showImportProgress("Импортируем CSV...");

        SpotifyImportService.Progress progressCallback = (done, total, message) -> postToUi(() -> {
            if (total > 0) {
                progress.setProgress((int) (1000f * done / total));
                status.setText("Обработано " + done + " из " + total + "\n" + message);
            } else {
                status.setText(message);
            }
        });

        SpotifyImportService.Callback callback = new SpotifyImportService.Callback() {
            @Override
            public void onDone(SpotifyImportService.Result result) {
                postToUi(() -> showImportResult(result, parsed.snapshot != null && parsed.snapshot.partial,
                        result.playlistName));
            }

            @Override
            public void onError(Throwable error) {
                postToUi(() -> {
                    boolean canceled = cancelRequested;
                    cancelRequested = false;
                    running = false;
                    hideProgress();
                    if (canceled) {
                        return;
                    }
                    Runnable retry = () -> runCsv(parsed, finalKey, finalName, source,
                            targetOwner, targetPlaylist, managedTarget);
                    ImportProgressDb.PausedJob job = findPausedJob(finalKey);
                    String reason = job == null ? "" : CsvImportStatus.reason(job.status);
                    if (!reason.isEmpty() && !isCaptchaPaused(job)) {
                        importDialog()
                                .setTitle("Импорт CSV приостановлен")
                                .setMessage(CsvImportStatus.savedProgress(
                                        job.status, job.added, job.miss, job.total))
                                .setPositiveButton("Закрыть", null)
                                .show();
                    } else {
                        showCaptchaOrError(error, finalKey, parsed.tracks.size(), retry);
                    }
                });
            }
        };

        currentTask = submitIfActive(() -> {
            if (targetPlaylist == 0 && targetOwner != 0) {
                SpotifyImportService.importCsvToMyMusic(this, finalKey, finalName,
                        parsed.tracks, source, progressCallback, callback);
            } else {
                SpotifyImportService.importTracks(this, finalKey, finalName, parsed.tracks,
                        source, targetOwner, targetPlaylist, managedTarget,
                        parsed.snapshot == null ? null : parsed.snapshot.fileHash,
                        progressCallback, callback);
            }
        });
        if (currentTask == null) {
            running = false;
            hideProgress();
        }
    }

    private void showImportResult(SpotifyImportService.Result result, boolean partialSource, String targetName) {
        boolean canceled = cancelRequested;
        cancelRequested = false;
        afterImport();
        if (canceled) {
            return;
        }

        boolean myMusic = result.playlistId == 0;
        String target = myMusic ? "«Моя музыка»"
                : TextUtils.isEmpty(targetName) ? "плейлист" : "«" + targetName + "»";
        String title;
        if (result.notFound > 0 || result.failed > 0 || partialSource) {
            title = result.added == 0 ? "Импорт завершён без добавлений" : "Импорт завершён частично";
        } else {
            title = result.added == 0 ? "Новых треков нет" : "Импорт завершён";
        }

        StringBuilder builder = new StringBuilder("Куда: ").append(target)
                .append("\n\nДобавлено за этот запуск: ").append(result.added)
                .append("\nУже было: ").append(result.skipped)
                .append("\nНе найдено: ").append(result.notFound)
                .append("\nОшибок добавления: ").append(result.failed);
        if (partialSource) {
            builder.append("\n\nCSV прочитан частично.");
        }
        int limit = Math.min(result.notFoundTracks.size(), 100);
        if (limit > 0) {
            builder.append("\n\nНе найденные треки\n");
        }
        for (int i = 0; i < limit; i++) {
            builder.append("• ").append(result.notFoundTracks.get(i)).append('\n');
        }
        if (result.notFoundTracks.size() > limit) {
            builder.append("… и ещё ").append(result.notFoundTracks.size() - limit).append('\n');
        }

        TextView body = text(builder.toString().trim(), 15, text(), false);
        body.setPadding(dp(20), dp(8), dp(20), dp(8));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(body);

        AlertDialog.Builder dialog = importDialog()
                .setTitle(title)
                .setView(scroll)
                .setNegativeButton("Закрыть", null);
        if (result.ownerId != 0) {
            dialog.setPositiveButton(myMusic ? "Моя музыка" : "Открыть плейлист",
                    (clicked, which) -> openImportTarget(result.ownerId, result.playlistId));
        }
        dialog.show();
    }

    private void openImportTarget(int ownerId, int playlistId) {
        String path = playlistId == 0 ? "audios" + ownerId + "?section=all"
                : "music/album/" + ownerId + "_" + playlistId;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://vk.com/" + path))
                    .setPackage(getPackageName()));
        } catch (android.content.ActivityNotFoundException error) {
            Toast.makeText(this, "Не удалось открыть музыкальный раздел", Toast.LENGTH_SHORT).show();
        }
    }

    private void afterImport() {
        renderImportOptions();
    }

    private void renderImportOptions() {
        running = false;
        resuming = false;
        hideProgress();
        content.removeAllViews();
        addImportSettings();
    }

    private String displayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(
                uri,
                new String[]{OpenableColumns.DISPLAY_NAME},
                null,
                null,
                null
        )) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0) {
                    String name = cursor.getString(index);
                    if (name != null && !name.isEmpty()) {
                        return name;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "Spotify CSV.csv";
    }

    private void showProgress(String message) {
        footer.setVisibility(View.VISIBLE);
        progress.setProgress(0);
        status.setText(message);
        if (cancelButton != null) {
            cancelButton.setVisibility(View.GONE);
        }
    }

    private void showImportProgress(String message) {
        showProgress(message);
        if (cancelButton != null) {
            cancelButton.setVisibility(View.VISIBLE);
        }
    }

    private void cancelImport() {
        if (!running) {
            return;
        }
        cancelRequested = true;
        Future<?> task = currentTask;
        if (task != null) {
            task.cancel(true);
        }
        running = false;
        hideProgress();
        Toast.makeText(this, "Отмена: прогресс сохранён", Toast.LENGTH_SHORT).show();
    }

    private void hideProgress() {
        footer.setVisibility(View.GONE);
        if (cancelButton != null) {
            cancelButton.setVisibility(View.GONE);
        }
        updatePausedJobs();
    }

    private void updatePausedJobs() {
        if (pausedJobs == null) {
            return;
        }
        int count = ImportProgressDb.get(this).paused(AccountManagerUtils.getUserId()).size();
        pausedJobs.setVisibility(count > 0 ? View.VISIBLE : View.GONE);
        pausedCount.setText("Прерванные задания: " + count);
    }

    private void showPausedJobs() {
        if (isBusy()) {
            return;
        }
        List<ImportProgressDb.PausedJob> jobs =
                ImportProgressDb.get(this).paused(AccountManagerUtils.getUserId());
        if (jobs.isEmpty()) {
            updatePausedJobs();
            Toast.makeText(this, "Нет прерванных импортов", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] titles = new String[jobs.size()];
        for (int i = 0; i < jobs.size(); i++) {
            ImportProgressDb.PausedJob job = jobs.get(i);
            titles[i] = jobLabel(job) + "\n" + CsvImportStatus.savedProgress(
                    job.status, job.added, job.miss, job.total);
        }
        importDialog()
                .setTitle("Прерванные импорты")
                .setItems(titles, (dialog, which) -> showPausedJobActions(jobs.get(which)))
                .setNegativeButton("Закрыть", null)
                .show();
    }

    private void showPausedJobActions(ImportProgressDb.PausedJob job) {
        String[] actions = {"Продолжить", "Повторить ненайденные", "Забыть"};
        importDialog()
                .setTitle(jobLabel(job))
                .setItems(actions, (dialog, which) -> {
                    if (which == 0) {
                        resumeJob(job);
                    } else if (which == 1) {
                        ImportProgressDb.get(this).retryMisses(
                                AccountManagerUtils.getUserId(), job.key);
                        Toast.makeText(this, "Ненайденные будут искать снова", Toast.LENGTH_SHORT).show();
                    } else {
                        ImportProgressDb.get(this).clear(AccountManagerUtils.getUserId(), job.key);
                        updatePausedJobs();
                    }
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void resumeJob(ImportProgressDb.PausedJob job) {
        if (isBusy()) {
            Toast.makeText(this, "Дождитесь завершения операции", Toast.LENGTH_SHORT).show();
            return;
        }
        if (isCaptchaPaused(job)) {
            showCaptchaDialog(job.captchaChallenge(), job, 0, () -> resumeJobInternal(job));
            return;
        }
        resumeJobInternal(job);
    }

    private void resumeJobInternal(ImportProgressDb.PausedJob job) {
        if (isBusy()) {
            Toast.makeText(this, "Дождитесь завершения операции", Toast.LENGTH_SHORT).show();
            return;
        }
        // BUG-26: legacy row-based item keys cannot be matched to the new stable keys. Warn instead
        // of silently re-searching; already added VK uids are still de-duplicated.
        try {
            if (ImportProgressDb.get(this).hasLegacyItems(
                    AccountManagerUtils.getUserId(), job.key)) {
                Toast.makeText(this,
                        "Импорт сохранён в старом формате: часть треков будет найдена заново, "
                                + "уже добавленные не дублируются",
                        Toast.LENGTH_LONG).show();
            }
        } catch (Throwable ignored) {
        }
        if (job.key != null && job.key.startsWith("csv:")) {
            resumeCsv(job);
            return;
        }
        if (job.key != null && job.key.startsWith("local")) {
            resumeLocal(job);
            return;
        }
        Toast.makeText(this, "Для этого задания выберите CSV и существующий плейлист", Toast.LENGTH_LONG).show();
    }

    private boolean isBusy() {
        return running || resuming;
    }

    // TEMP-UI(BUG-16): ручное подтверждение в диалоге импорта. Удалить после редизайна.
    private void showCaptchaOrError(Throwable error, Runnable retry) {
        showCaptchaOrError(error, null, 0, retry);
    }

    private ImportProgressDb.PausedJob findPausedJob(String jobKey) {
        int account = AccountManagerUtils.getUserId();
        if (jobKey != null && account != 0) {
            for (ImportProgressDb.PausedJob job : ImportProgressDb.get(this).paused(account)) {
                if (jobKey.equals(job.key)) {
                    return job;
                }
            }
        }
        return null;
    }

    private void showCaptchaOrError(Throwable error, String jobKey, int total, Runnable retry) {
        CaptchaChallenge challenge = CaptchaChallenge.from(error);
        ImportProgressDb.PausedJob job = findPausedJob(jobKey);
        ImportProgressDb.PausedJob saved = job != null && isCaptchaPaused(job) ? job : null;
        if (challenge != null || saved != null || isCaptchaFailure(error)) {
            showCaptchaDialog(challenge != null || saved == null ? challenge : saved.captchaChallenge(),
                    saved, total, retry);
        } else {
            Toast.makeText(this, "Ошибка: " + message(error), Toast.LENGTH_LONG).show();
        }
    }

    private static boolean isCaptchaPaused(ImportProgressDb.PausedJob job) {
        return job.status != null && job.status.contains("captcha");
    }

    private static boolean isCaptchaFailure(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof RateLimiter.CaptchaRequiredException
                    || (cause instanceof VKApiExecutionException
                    && RateLimiter.isCaptcha(((VKApiExecutionException) cause).d()))) {
                return true;
            }
            String detail = cause.getMessage();
            if (detail != null && (detail.contains("Can't confirm validation")
                    || detail.contains("Captcha needed")
                    || detail.contains("VK captcha required"))) {
                return true;
            }
        }
        return false;
    }

    private void showCaptchaDialog(CaptchaChallenge challenge, ImportProgressDb.PausedJob job,
                                   int total, Runnable retry) {
        String savedProgress = "Операция приостановлена";
        if (job != null) {
            int processed = job.added + job.matched + job.miss;
            savedProgress = total > 0
                    ? "Прогресс сохранён (" + processed + " из " + Math.max(total, job.total) + ")"
                    : "Прогресс сохранён (обработано " + processed + ")";
        }
        boolean hasImageCode = challenge != null && challenge.hasSid() && challenge.hasImage();
        boolean hasValidation = challenge != null && challenge.hasValidationUrl();
        int account = AccountManagerUtils.getUserId();
        int theme = ThemesUtils.isDarkTheme() ? android.R.style.Theme_Material_Dialog_Alert
                : android.R.style.Theme_Material_Light_Dialog_Alert;
        android.app.AlertDialog.Builder builder = new android.app.AlertDialog.Builder(this, theme);
        Context context = builder.getContext();
        ScrollView scroll = new ScrollView(context);
        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setFocusableInTouchMode(true);
        root.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        root.setPadding(dp(24), dp(12), dp(24), dp(8));
        scroll.addView(root);

        TextView progressLabel = new TextView(context);
        progressLabel.setTextSize(16);
        progressLabel.setText(savedProgress);
        root.addView(progressLabel);

        ImageView image = new ImageView(context);
        image.setAdjustViewBounds(true);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setMaxHeight(dp(144));
        image.setContentDescription("Изображение капчи VK. Введите код с картинки");
        image.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        ViewCompat.setScreenReaderFocusable(image, true);
        image.setVisibility(View.GONE);
        root.addView(image, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView hint = new TextView(context);
        hint.setTextSize(16);
        hint.setPadding(0, dp(8), 0, dp(8));
        hint.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        hint.setText(hasImageCode ? "Загружаем картинку…"
                : hasValidation ? "Пройдите подтверждение VK в браузере"
                : "VK не передал данные для ручного подтверждения");
        root.addView(hint);

        if (challenge != null && !challenge.confirmationText.isEmpty()) {
            TextView confirmation = new TextView(context);
            confirmation.setTextSize(16);
            confirmation.setText(challenge.confirmationText);
            confirmation.setPadding(0, 0, 0, dp(8));
            root.addView(confirmation);
        }

        EditText input = new EditText(context);
        input.setHint("Код с картинки");
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setImeOptions(EditorInfo.IME_ACTION_DONE);
        input.setVisibility(View.GONE);
        root.addView(input);

        builder.setTitle("Подтверждение VK").setView(scroll).setNegativeButton("Позже", null);
        if (hasImageCode) {
            builder.setPositiveButton("Отправить", null);
        }
        android.app.AlertDialog dialog = builder.create();
        dialog.setCanceledOnTouchOutside(false);
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        root.requestFocus();

        if (hasValidation) {
            Button open = new Button(context);
            open.setText("Открыть подтверждение в браузере");
            open.setAllCaps(false);
            open.setMinHeight(dp(48));
            root.addView(open);
            Button resume = new Button(context);
            resume.setText(job == null ? "Продолжить операцию" : "Продолжить импорт");
            resume.setAllCaps(false);
            resume.setMinHeight(dp(48));
            resume.setVisibility(View.GONE);
            root.addView(resume);
            open.setOnClickListener(v -> {
                if (openValidationUrl(challenge.validationUrl)) {
                    resume.setVisibility(View.VISIBLE);
                    hint.setText("После подтверждения вернитесь сюда и нажмите «"
                            + resume.getText() + "»");
                }
            });
            resume.setOnClickListener(v -> {
                clearCaptcha(job, account);
                retryCaptcha(dialog, account, null, retry);
            });
        }

        Button refresh = new Button(context);
        refresh.setText("Получить новую капчу");
        refresh.setAllCaps(false);
        refresh.setMinHeight(dp(48));
        refresh.setOnClickListener(v -> {
            clearCaptcha(job, account);
            dialog.dismiss();
            retry.run();
        });
        root.addView(refresh);

        dialog.show();
        dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).setAllCaps(false);
        if (!hasImageCode) {
            return;
        }

        Button submit = dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE);
        submit.setAllCaps(false);
        submit.setEnabled(false);
        submit.setOnClickListener(v -> {
            String key = input.getText().toString().trim();
            if (key.isEmpty()) {
                input.requestFocus();
                input.setError("Введите код с картинки");
                return;
            }
            retryCaptcha(dialog, account, new CaptchaChallenge.Answer(challenge, key), retry);
        });
        input.setOnEditorActionListener((v, action, event) ->
                action == EditorInfo.IME_ACTION_DONE && submit.performClick());

        executeIfActive(() -> {
            byte[] bytes = CaptchaImageLoader.loadForManualEntry(challenge.imageUrl);
            android.graphics.Bitmap bitmap = bytes == null
                    ? null : BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            boolean placeholder = bytes != null && CaptchaImageLoader.isPlaceholder(bytes);
            postToUi(() -> {
                if (!dialog.isShowing()) {
                    return;
                }
                if (bitmap != null) {
                    image.setImageBitmap(bitmap);
                    image.setVisibility(View.VISIBLE);
                    if (placeholder) {
                        hint.setText("VK вернул заглушку вместо картинки. "
                                + "Нажмите «Получить новую капчу».");
                    } else {
                        hint.setText("Введите код с картинки");
                    }
                } else if (hasValidation) {
                    hint.setText("Картинка недоступна. Подтвердите в браузере.");
                } else {
                    hint.setText("Картинка недоступна. Нажмите «Получить новую капчу».");
                }
                input.setVisibility(View.VISIBLE);
                dialog.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
                submit.setEnabled(true);
                input.requestFocus();
            });
        });
    }

    private void clearCaptcha(ImportProgressDb.PausedJob job, int account) {
        if (job == null || job.key == null) {
            return;
        }
        try {
            ImportProgressDb db = ImportProgressDb.get(this);
            db.clearCaptcha(account, job.key);
            // The challenge is gone; a later "Продолжить" must retry the request instead of
            // reopening an empty captcha dialog.
            db.setStatus(account, job.key, "paused");
        } catch (Throwable ignored) {
        }
    }

    private void retryCaptcha(android.app.AlertDialog dialog, int account,
                              CaptchaChallenge.Answer answer, Runnable retry) {
        if (!dialog.isShowing() || !isUiActive()) {
            return;
        }
        if (account != AccountManagerUtils.getUserId() || isBusy()) {
            Toast.makeText(this, "Откройте задание заново", Toast.LENGTH_SHORT).show();
            dialog.dismiss();
            return;
        }
        if (answer != null) {
            VkPlaylistApi.setPendingCaptcha(answer);
        }
        dialog.dismiss();
        retry.run();
    }

    private boolean openValidationUrl(String value) {
        String url = value.trim();
        if (url.startsWith("//")) {
            url = "https:" + url;
        } else if (url.startsWith("/")) {
            url = "https://vk.com" + url;
        }
        Uri uri = Uri.parse(url);
        if (!"https".equalsIgnoreCase(uri.getScheme()) || TextUtils.isEmpty(uri.getHost())) {
            Toast.makeText(this, "Недоступная ссылка подтверждения VK", Toast.LENGTH_SHORT).show();
            return false;
        }
        try {
            CustomTabsIntent customTabs = new CustomTabsIntent.Builder()
                    .setToolbarColor(ThemesUtils.getHeaderBackground())
                    .setShowTitle(true)
                    .build();
            customTabs.launchUrl(this, uri);
            return true;
        } catch (android.content.ActivityNotFoundException error) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, uri));
                return true;
            } catch (android.content.ActivityNotFoundException ignored) {
                Toast.makeText(this, "Не удалось открыть подтверждение", Toast.LENGTH_SHORT).show();
                return false;
            }
        }
    }

    /** BUG-37: resume CSV from the persisted URI without asking for the file again. */
    private void resumeCsv(ImportProgressDb.PausedJob job) {
        String source = job.source;
        if (source != null && (source.startsWith("content:") || source.startsWith("file:"))) {
            final String finalSource = source;
            resuming = true; // BUG-47: block other imports while the saved URI is being parsed
            showProgress("Читаем CSV...");
            executeIfActive(() -> {
                try (InputStream input = getContentResolver().openInputStream(Uri.parse(finalSource))) {
                    if (input == null) {
                        throw new IllegalStateException("Не удалось открыть CSV");
                    }
                    CsvPlaylistParser.Result parsed =
                            CsvPlaylistParser.parse(displayName(Uri.parse(finalSource)), input);
                    postToUi(() -> {
                        if (!resuming) {
                            return;
                        }
                        resuming = false;
                        if (running) {
                            hideProgress();
                            Toast.makeText(this, "Дождитесь завершения операции",
                                    Toast.LENGTH_SHORT).show();
                            return;
                        }
                        runCsv(parsed, job.key, jobLabel(job), finalSource,
                                job.ownerId, job.playlistId, false);
                    });
                } catch (Throwable error) {
                    postToUi(() -> {
                        resuming = false;
                        hideProgress();
                        Toast.makeText(this,
                                "Не удалось открыть CSV: " + message(error),
                                Toast.LENGTH_LONG).show();
                        pickCsv(job.key, jobLabel(job));
                    });
                }
            });
            return;
        }
        pickCsv(job.key, jobLabel(job));
    }

    /** BUG-37: resume local import from the saved SAF folder (or default Music/Download). */
    private void resumeLocal(ImportProgressDb.PausedJob job) {
        String source = job.source;
        if (source == null || source.isEmpty()) {
            source = Preferences.getString(PREF_LOCAL_TREE);
        }
        final String finalSource = source == null || source.isEmpty() ? "media" : source;

        running = true;
        showProgress("Ищем аудиофайлы...");
        executeIfActive(() -> {
            try {
                List<SpotifyTrack> tracks;
                String label;
                if ("media".equals(finalSource)) {
                    tracks = LocalMusicScanner.scan(this, LocalMusicScanner.defaultFolder());
                    label = "Music/ и Download/";
                } else {
                    Uri uri = Uri.parse(finalSource);
                    tracks = LocalMusicScanner.scanTree(this, uri);
                    label = folderName(uri);
                }
                postToUi(() -> {
                    if (tracks.isEmpty()) {
                        running = false;
                        hideProgress();
                        Toast.makeText(this, "В " + label + " нет аудиофайлов",
                                Toast.LENGTH_LONG).show();
                        return;
                    }

                    // BUG-51: resume only the tracks selected when the job started, not the whole folder.
                    boolean knownSource = job.source != null && !job.source.isEmpty();
                    Set<String> saved = job.selectedIds();
                    if (knownSource && !saved.isEmpty()) {
                        List<SpotifyTrack> selected = filterTracks(tracks, saved);
                        if (!selected.isEmpty()) {
                            runLocalImport(selected, true, job.ownerId, job.playlistId,
                                    finalSource, false);
                            return;
                        }
                    }

                    if (FeatureFlags.isEnabled(FeatureFlags.Flag.IMPORT_UI)) {
                        hideProgress();
                        if (knownSource && !saved.isEmpty()) {
                            Toast.makeText(this,
                                    "Сохранённый набор не найден в папке — выберите треки заново",
                                    Toast.LENGTH_LONG).show();
                        }
                        showLocalTrackSelection(tracks, finalSource, label, job);
                        return;
                    }

                    runLocalImport(tracks, true, job.ownerId, job.playlistId, finalSource);
                });
            } catch (Throwable error) {
                postToUi(() -> {
                    running = false;
                    hideProgress();
                    Toast.makeText(this, "Ошибка сканирования: " + message(error),
                            Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private static List<SpotifyTrack> filterTracks(List<SpotifyTrack> tracks, Set<String> ids) {
        List<SpotifyTrack> result = new ArrayList<>();
        if (ids == null || ids.isEmpty()) {
            return result;
        }
        for (SpotifyTrack track : tracks) {
            if (track != null && ids.contains(track.id)) {
                result.add(track);
            }
        }
        return result;
    }

    private static String jobLabel(ImportProgressDb.PausedJob job) {
        if (job.label != null && !job.label.isEmpty()) {
            return job.label;
        }
        if (job.key != null && job.key.startsWith("csv:")) {
            return job.key.substring("csv:".length());
        }
        if (job.key != null && job.key.startsWith("local")) {
            return "Локальная музыка";
        }
        if (job.key != null && job.key.startsWith("spotify:")) {
            return "Spotify";
        }
        return job.key == null ? "Импорт" : job.key;
    }

    private int dp(int value) {
        return Math.round(AndroidUtils.dp2px(value));
    }

    private int background() {
        if (!ThemesUtils.isDarkTheme()) {
            return ThemesUtils.getBackgroundContent();
        }
        return ThemesUtils.isAmoledTheme() ? Color.BLACK : ThemesUtils.getBackgroundContent();
    }

    private int text() {
        return ThemesUtils.isDarkTheme() ? Color.WHITE : ThemesUtils.getTextAttr();
    }

    private int secondaryText() {
        return ThemesUtils.isDarkTheme() ? 0xB3FFFFFF : ThemesUtils.getSTextAttr();
    }

    private int accent() {
        int reserved = ThemesUtils.getReservedAccent();
        return reserved != Color.TRANSPARENT ? reserved : ThemesUtils.getAccentColor();
    }

    private static int withAlpha(int color, int alpha) {
        return Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color));
    }

    private TextView text(String value, int size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
        view.setTextColor(color);
        if (bold) {
            view.setTypeface(Typeface.DEFAULT_BOLD);
        }
        return view;
    }

    private TextView button(String label) {
        int fill = accent();
        int foreground = androidx.core.graphics.ColorUtils.calculateLuminance(fill) > 0.179
                ? Color.BLACK : Color.WHITE;
        TextView view = text(label, 14, foreground, true);
        view.setGravity(Gravity.CENTER);
        view.setMinHeight(dp(48));
        view.setPaddingRelative(dp(12), dp(6), dp(12), dp(6));
        view.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(withAlpha(foreground, 36)),
                rounded(fill, fill, 10), null));
        return view;
    }

    private GradientDrawable rounded(int fill, int stroke, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.RECTANGLE);
        drawable.setCornerRadius(dp(radius));
        drawable.setColor(fill);
        drawable.setStroke(dp(1), stroke);
        return drawable;
    }

    private static String message(Throwable error) {
        String message = error == null ? null : error.getMessage();
        if (message == null || message.isEmpty()) {
            return error == null ? "неизвестная ошибка" : error.getClass().getSimpleName();
        }
        Throwable current = error;
        while (current != null) {
            if (current instanceof ImportBudgetExceededException) {
                return "Достигнут лимит добавлений "
                        + ((ImportBudgetExceededException) current).limit
                        + "/час. Увеличьте лимит в экране импорта и нажмите «Продолжить».";
            }
            current = current.getCause();
        }
        if (isCaptchaFailure(error)) {
            return "VK требует подтверждение, но данные капчи не получены.";
        }
        return message;
    }
}
