// SPDX-License-Identifier: MIT
package ru.vtosters.lite.music.spotify;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import com.vk.api.sdk.exceptions.VKApiExecutionException;
import com.vk.core.dialogs.alert.VkAlertDialog;
import com.vk.dto.music.MusicTrack;
import com.vtosters.lite.R;

import ru.vtosters.hooks.other.ThemesUtils;
import ru.vtosters.lite.concurrent.VTExecutors;
import ru.vtosters.lite.core.flags.FeatureFlags;
import ru.vtosters.lite.core.net.RateLimiter;
import ru.vtosters.lite.music.repository.MusicBulkService;
import ru.vtosters.lite.ui.fragments.BaseToolbarFragment;
import ru.vtosters.lite.utils.AndroidUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.function.Supplier;

public final class MusicDedupeFragment extends BaseToolbarFragment {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<MusicDedupe.LibrarySection, CheckBox> playlists = new LinkedHashMap<>();
    private final Map<MusicDedupe.Section, Map<MusicTrack, CheckBox>> removalChoices = new LinkedHashMap<>();
    private LinearLayout playlistList;
    private LinearLayout results;
    private TextView status;
    private RadioGroup source;
    private RadioButton myMusic;
    private ProgressBar progress;
    private Button find;
    private Button delete;
    private boolean deleting;
    private boolean playlistsRequested;
    private String playlistMessage;
    private int account;
    private int viewGeneration;
    private Future<?> work;

    @Override
    public View onCreateContent(LayoutInflater inflater, Bundle bundle) {
        setTitle("Поиск повторов");
        setNavigationIconEnabled(true);
        Context context = inflater.getContext();
        LinearLayout screen = column(context);
        screen.setBackgroundColor(ThemesUtils.getBackgroundPage());
        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        screen.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout content = column(context);
        int padding = AndroidUtils.dp2px(16);
        content.setPadding(padding, padding, padding, padding);
        scroll.addView(content);
        if (!FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_DEDUPE)) {
            addText(content, "Поиск повторов выключен", false);
            return screen;
        }

        account = VkPlaylistApi.currentUserId();
        addText(content, "Где искать", true);
        LinearLayout filters = panel(content, 0);
        source = new RadioGroup(context);
        myMusic = addSource("Моя музыка");
        addSource("Выбранные плейлисты");
        filters.addView(source);
        playlistList = column(context);
        playlistList.setVisibility(View.GONE);
        filters.addView(playlistList);

        LinearLayout footer = new LinearLayout(context);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.setBackgroundColor(ThemesUtils.getBackgroundContent());
        footer.setPaddingRelative(padding, AndroidUtils.dp2px(8), padding, AndroidUtils.dp2px(8));
        screen.addView(footer, -1, -2);
        find = actionButton(context);
        find.setText("Найти повторы");
        find.setOnClickListener(v -> {
            if (source.getCheckedRadioButtonId() != myMusic.getId() && !playlistsRequested) {
                loadPlaylists();
            } else {
                scan();
            }
        });
        footer.addView(find, new LinearLayout.LayoutParams(0, -2, 1));
        delete = actionButton(context);
        delete.setOnClickListener(v -> confirmRemoval());
        delete.setVisibility(View.GONE);
        LinearLayout.LayoutParams deleteParams = new LinearLayout.LayoutParams(0, -2, 1);
        deleteParams.setMarginStart(AndroidUtils.dp2px(8));
        footer.addView(delete, deleteParams);

        LinearLayout feedback = new LinearLayout(context);
        feedback.setGravity(Gravity.CENTER_VERTICAL);
        content.addView(feedback, -1, -2);
        progress = new ProgressBar(context);
        progress.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        progress.setVisibility(View.GONE);
        int spinnerSize = AndroidUtils.dp2px(24);
        LinearLayout.LayoutParams progressParams = new LinearLayout.LayoutParams(spinnerSize, spinnerSize);
        progressParams.setMarginEnd(AndroidUtils.dp2px(8));
        feedback.addView(progress, progressParams);
        status = addText(feedback, account > 0 ? "" : "Аккаунт не определён", false);
        status.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        results = column(context);
        content.addView(results);

        source.check(myMusic.getId());
        source.setOnCheckedChangeListener((group, checked) -> {
            boolean playlistMode = checked != myMusic.getId();
            playlistList.setVisibility(playlistMode ? View.VISIBLE : View.GONE);
            clearResults();
            status.setText(playlistMode ? playlistMessage : "");
            if (playlistMode && !playlistsRequested && account > 0) {
                loadPlaylists();
            }
            updateControls();
        });
        updateControls();
        return screen;
    }

    private RadioButton addSource(String label) {
        RadioButton button = new RadioButton(source.getContext());
        button.setId(View.generateViewId());
        styleChoice(button, label);
        source.addView(button, -1, -2);
        return button;
    }

    private void styleChoice(CompoundButton button, String label) {
        button.setText(label);
        button.setTextSize(16);
        button.setTextColor(ThemesUtils.getTextAttr());
        button.setButtonTintList(new ColorStateList(
                new int[][]{
                        {-android.R.attr.state_enabled},
                        {android.R.attr.state_checked},
                        {}
                },
                new int[]{ThemesUtils.getSTextAttr(), ThemesUtils.getAccentColor(), ThemesUtils.getTextAttr()}
        ));
        button.setMinHeight(AndroidUtils.dp2px(48));
        button.setCompoundDrawablePadding(AndroidUtils.dp2px(8));
    }

    private void loadPlaylists() {
        playlistsRequested = true;
        int requestAccount = account;
        start("Загрузка плейлистов…", () -> {
            try {
                if (VkPlaylistApi.currentUserId() != requestAccount) {
                    throw new VkPlaylistApi.AccountChangedException();
                }
                List<MusicDedupe.LibrarySection> sections = MusicDedupe.librarySections();
                return () -> showPlaylists(sections);
            } catch (Exception error) {
                String message = loadError(error);
                return () -> {
                    playlistsRequested = false;
                    playlistMessage = message;
                    status.setText(message);
                };
            }
        });
    }

    private void showPlaylists(List<MusicDedupe.LibrarySection> sections) {
        for (MusicDedupe.LibrarySection section : sections) {
            if (section.isMyMusic() || section.account != account) {
                continue;
            }
            CheckBox check = new CheckBox(playlistList.getContext());
            styleChoice(check, section.name);
            check.setOnCheckedChangeListener((button, checked) -> {
                clearResults();
                status.setText("");
                updateControls();
            });
            playlists.put(section, check);
            playlistList.addView(check, -1, -2);
        }
        playlistMessage = playlists.isEmpty() ? "Плейлистов нет" : "";
        status.setText(playlistMessage);
    }

    private List<MusicDedupe.LibrarySection> selection() {
        List<MusicDedupe.LibrarySection> selected = new ArrayList<>();
        if (source.getCheckedRadioButtonId() == myMusic.getId()) {
            selected.add(MusicDedupe.LibrarySection.myMusic(account));
        } else {
            playlists.forEach((section, check) -> {
                if (check.isChecked()) {
                    selected.add(section);
                }
            });
        }
        return selected;
    }

    private void scan() {
        List<MusicDedupe.LibrarySection> selected = selection();
        if (work != null || deleting || account <= 0 || selected.isEmpty()) {
            return;
        }
        int scanAccount = account;
        clearResults();
        start("Проверка выбранных разделов…", () -> {
            MusicDedupe.Report report;
            try {
                report = MusicDedupe.scanSelection(selected, scanAccount);
            } catch (RuntimeException error) {
                return () -> status.setText("Не удалось выполнить проверку");
            }
            return () -> showReport(report);
        });
    }

    private void showReport(MusicDedupe.Report report) {
        status.setText(reportStatus(report));
        if (!report.complete) {
            addText(results, "Удаление доступно после полной проверки.", false);
        }
        for (MusicDedupe.Section section : report.sections) {
            addText(results, section.name, true);
            if (!section.isComplete()) {
                addText(results, sectionStatus(section.status), false);
                continue;
            }
            if (section.exact.isEmpty() && section.similar.isEmpty()) {
                addText(results, section.total == 0 ? "Здесь нет треков" : "Повторов нет", false);
            }
            showGroups("Точные совпадения", section.exact, null,
                    "У этих записей один ID. Удаление отдельной копии недоступно.");
            showGroups("Похожие треки", section.similar, report.complete ? section : null, null);
        }
        if (!removalChoices.isEmpty()) {
            delete.setVisibility(View.VISIBLE);
            updateRemovalButton();
        }
        revealStatus();
    }

    static String reportStatus(MusicDedupe.Report report) {
        if (report.complete) {
            return "Проверка завершена";
        }
        boolean hasResults = false;
        String reason = "Ошибка при чтении музыки";
        for (MusicDedupe.Section section : report.sections) {
            switch (section.status) {
                case OK:
                    hasResults = true;
                    break;
                case CAPTCHA:
                case FLOOD:
                case ACCOUNT_CHANGED:
                    reason = sectionStatus(section.status);
                    break;
                default:
                    break;
            }
        }
        return (hasResults ? "Частичный результат. " : "Проверка не завершена. ") + reason;
    }

    private static String sectionStatus(MusicDedupe.Status status) {
        switch (status) {
            case CAPTCHA: return "VK запросил капчу (код 14). Проверка остановлена";
            case FLOOD: return "VK ограничил запросы (код 9). Проверка остановлена";
            case ACCOUNT_CHANGED: return "Аккаунт сменился";
            case NOT_SCANNED: return "Раздел не проверен";
            default: return "Не удалось прочитать раздел";
        }
    }

    private static String loadError(Exception error) {
        if (error instanceof VKApiExecutionException) {
            int code = ((VKApiExecutionException) error).d();
            if (RateLimiter.isFloodLike(code)) {
                return sectionStatus(MusicDedupe.Status.FLOOD);
            }
            if (RateLimiter.isCaptcha(code)) {
                return sectionStatus(MusicDedupe.Status.CAPTCHA);
            }
        }
        return "Не удалось загрузить плейлисты";
    }

    private void showGroups(String title, List<MusicDedupe.Group> groups, MusicDedupe.Section section,
                            String description) {
        if (groups.isEmpty()) {
            return;
        }
        addText(results, title + " · " + groups.size(), true).setTextColor(ThemesUtils.getAccentColor());
        if (description != null) {
            addText(results, description, false).setTextColor(ThemesUtils.getSTextAttr());
        }
        Set<String> protectedUids = section == null
                ? Collections.emptySet() : MusicDedupeDeletion.protectedUids(section);
        Set<String> shown = new HashSet<>();
        for (MusicDedupe.Group group : groups) {
            LinearLayout rows = panel(results, 6);
            for (MusicTrack track : group.tracks) {
                String uid = track.y1();
                int seconds = Math.max(0, track.h);
                String label = String.format(Locale.ROOT, "%s · %d:%02d",
                        MusicDedupe.display(track), seconds / 60, seconds % 60);
                if (section == null || uid == null || uid.isEmpty() || protectedUids.contains(uid)
                        || !shown.add(uid)) {
                    TextView readOnly = addText(rows, protectedUids.contains(uid)
                            ? label + "\nОстанется в разделе" : label, false);
                    readOnly.setGravity(Gravity.CENTER_VERTICAL);
                    readOnly.setMinHeight(AndroidUtils.dp2px(48));
                    continue;
                }
                CheckBox choice = new CheckBox(rows.getContext());
                styleChoice(choice, label + "\nID " + uid);
                removalChoices.computeIfAbsent(section, ignored -> new LinkedHashMap<>())
                        .put(track, choice);
                choice.setOnCheckedChangeListener((button, checked) -> updateRemovalButton());
                rows.addView(choice, -1, -2);
            }
        }
    }

    private void updateRemovalButton() {
        int count = 0;
        for (Map<MusicTrack, CheckBox> choices : removalChoices.values()) {
            for (CheckBox choice : choices.values()) {
                if (choice.isChecked()) {
                    count++;
                }
            }
        }
        delete.setText(count == 0 ? "Удалить выбранные" : "Удалить выбранные · " + count);
        delete.setEnabled(count > 0);
    }

    private void confirmRemoval() {
        Map<MusicDedupe.Section, List<MusicTrack>> selected = new LinkedHashMap<>();
        StringBuilder message = new StringBuilder("Будут удалены выбранные треки:");
        removalChoices.forEach((section, choices) -> {
            List<MusicTrack> tracks = new ArrayList<>();
            choices.forEach((track, check) -> {
                if (check.isChecked()) {
                    tracks.add(track);
                }
            });
            if (!tracks.isEmpty()) {
                selected.put(section, tracks);
                message.append("\n• ").append(section.name).append(" — ").append(tracks.size());
            }
        });
        if (selected.isEmpty()) {
            return;
        }
        if (MusicDedupeDeletion.removesAllDistinct(selected)) {
            AndroidUtils.sendToast("Оставьте хотя бы одну версию трека в каждой группе");
            return;
        }
        int generation = viewGeneration;
        message.append("\n\nТреки будут убраны только из указанных разделов.");
        new VkAlertDialog.Builder(requireContext())
                .setTitle("Удалить выбранные?")
                .setMessage(message.toString())
                .setPositiveButton("Удалить", (dialog, which) -> {
                    if (generation == viewGeneration) {
                        removeSelected(selected);
                    }
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void removeSelected(Map<MusicDedupe.Section, List<MusicTrack>> selected) {
        if (deleting || work != null) {
            return;
        }
        if (VkPlaylistApi.currentUserId() != account) {
            clearResults();
            account = 0;
            status.setText("Аккаунт сменился. Откройте экран заново");
            updateControls();
            return;
        }
        if (MusicBulkService.isRunning()) {
            AndroidUtils.sendToast("Дождитесь завершения другой операции с музыкой");
            return;
        }
        int generation = viewGeneration;
        clearResults();
        deleting = true;
        status.setText("Удаляем выбранные треки…");
        updateControls();
        revealStatus();
        MusicDedupeDeletion.remove(selected.entrySet().iterator(), () -> generation == viewGeneration,
                message -> {
                    deleting = false;
                    status.setText(message + ". Чтобы обновить отчёт, нажмите «Найти повторы».");
                    updateControls();
                });
    }

    private void clearResults() {
        removalChoices.clear();
        delete.setVisibility(View.GONE);
        results.removeAllViews();
    }

    private void start(String message, Supplier<Runnable> task) {
        status.setText(message);
        int generation = viewGeneration;
        int requestAccount = account;
        work = VTExecutors.getIoExecutor().submit(() -> {
            Runnable render = task.get();
            main.post(() -> {
                if (generation != viewGeneration) {
                    return;
                }
                work = null;
                if (VkPlaylistApi.currentUserId() == requestAccount) {
                    render.run();
                } else {
                    account = 0;
                    status.setText("Аккаунт сменился. Откройте экран заново");
                }
                updateControls();
            });
        });
        updateControls();
        revealStatus();
    }

    private void updateControls() {
        boolean ready = work == null && !deleting && account > 0;
        for (int i = 0; i < source.getChildCount(); i++) {
            source.getChildAt(i).setEnabled(ready);
        }
        for (CheckBox check : playlists.values()) {
            check.setEnabled(ready);
        }
        boolean retryPlaylists = source.getCheckedRadioButtonId() != myMusic.getId() && !playlistsRequested;
        find.setText(retryPlaylists ? "Загрузить плейлисты" : "Найти повторы");
        find.setEnabled(ready && (retryPlaylists || !selection().isEmpty()));
        progress.setVisibility(work == null && !deleting ? View.GONE : View.VISIBLE);
    }

    private void revealStatus() {
        TextView feedback = status;
        feedback.post(() -> {
            if (feedback.isAttachedToWindow()) {
                feedback.requestRectangleOnScreen(new Rect(0, 0, feedback.getWidth(), feedback.getHeight()));
            }
        });
    }

    private static Button actionButton(Context context) {
        Button button = new Button(new ContextThemeWrapper(context, R.style.VKUIButton_Primary));
        button.setAllCaps(false);
        button.setSingleLine(false);
        button.setMinHeight(AndroidUtils.dp2px(48));
        return button;
    }

    private static LinearLayout panel(LinearLayout parent, int bottomMargin) {
        LinearLayout panel = column(parent.getContext());
        int side = AndroidUtils.dp2px(12);
        panel.setPaddingRelative(side, 0, side, 0);
        GradientDrawable background = new GradientDrawable();
        background.setColor(ThemesUtils.getBackgroundContent());
        background.setCornerRadius(side);
        panel.setBackground(background);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = AndroidUtils.dp2px(bottomMargin);
        parent.addView(panel, params);
        return panel;
    }

    private static LinearLayout column(Context context) {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private static TextView addText(LinearLayout parent, String value, boolean heading) {
        TextView text = new TextView(parent.getContext());
        text.setText(value);
        text.setTextColor(ThemesUtils.getTextAttr());
        text.setTextSize(heading ? 17 : 16);
        int spacing = AndroidUtils.dp2px(heading ? 12 : 4);
        text.setPadding(0, spacing, 0, spacing);
        if (heading) {
            text.setTypeface(text.getTypeface(), android.graphics.Typeface.BOLD);
        }
        if (heading && Build.VERSION.SDK_INT >= 28) {
            text.setAccessibilityHeading(true);
        }
        parent.addView(text, -1, -2);
        return text;
    }

    @Override
    public void onDestroyView() {
        viewGeneration++;
        if (work != null) {
            work.cancel(true);
            work = null;
        }
        playlists.clear();
        removalChoices.clear();
        delete = null;
        deleting = false;
        playlistsRequested = false;
        playlistMessage = null;
        super.onDestroyView();
    }
}
