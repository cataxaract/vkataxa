// SPDX-License-Identifier: MIT
package ru.vtosters.lite.music.spotify;

import android.content.Context;
import android.content.res.ColorStateList;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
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
        ScrollView scroll = new ScrollView(context);
        scroll.setBackgroundColor(ThemesUtils.getBackgroundContent());
        LinearLayout content = column(context);
        int padding = AndroidUtils.dp2px(16);
        content.setPadding(padding, padding, padding, padding);
        scroll.addView(content);
        if (!FeatureFlags.isEnabled(FeatureFlags.Flag.MUSIC_DEDUPE)) {
            addText(content, "Поиск повторов выключен", false);
            return scroll;
        }

        account = VkPlaylistApi.currentUserId();
        source = new RadioGroup(context);
        myMusic = addSource("Моя музыка");
        addSource("Выбранные плейлисты");
        content.addView(source);
        playlistList = column(context);
        playlistList.setVisibility(View.GONE);
        content.addView(playlistList);

        find = new Button(context);
        find.setText("Найти повторы");
        find.setSingleLine(false);
        find.setOnClickListener(v -> scan());
        content.addView(find, -1, -2);
        progress = new ProgressBar(context);
        progress.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        progress.setVisibility(View.GONE);
        content.addView(progress, AndroidUtils.dp2px(32), AndroidUtils.dp2px(32));
        status = addText(content, account > 0 ? "" : "Аккаунт не определён", false);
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
        return scroll;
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
        for (MusicDedupe.Section section : report.sections) {
            addText(results, section.name, true);
            if (!section.isComplete()) {
                addText(results, sectionStatus(section.status), false);
                continue;
            }
            if (section.exact.isEmpty() && section.similar.isEmpty()) {
                addText(results, section.total == 0 ? "Здесь нет треков" : "Повторов нет", false);
            }
            showGroups("Точные совпадения", section.exact, null);
            showGroups("Похожие треки", section.similar, report.complete ? section : null);
        }
        if (!removalChoices.isEmpty()) {
            addText(results, "Отметьте похожие треки, которые хотите убрать.", false);
            delete = new Button(results.getContext());
            delete.setText("Удалить выбранные");
            delete.setSingleLine(false);
            delete.setEnabled(false);
            delete.setOnClickListener(v -> confirmRemoval());
            results.addView(delete, -1, -2);
        }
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
            if (RateLimiter.isFloodControl(code)) {
                return sectionStatus(MusicDedupe.Status.FLOOD);
            }
            if (RateLimiter.isCaptcha(code)) {
                return sectionStatus(MusicDedupe.Status.CAPTCHA);
            }
        }
        return "Не удалось загрузить плейлисты";
    }

    private void showGroups(String title, List<MusicDedupe.Group> groups, MusicDedupe.Section section) {
        addText(results, title + " (" + groups.size() + ")", true);
        Set<String> protectedUids = section == null
                ? Collections.emptySet() : MusicDedupeDeletion.protectedUids(section);
        Set<String> shown = new HashSet<>();
        for (MusicDedupe.Group group : groups) {
            LinearLayout rows = column(results.getContext());
            int spacing = AndroidUtils.dp2px(8);
            rows.setPadding(0, 0, 0, spacing);
            results.addView(rows, -1, -2);
            for (MusicTrack track : group.tracks) {
                String uid = track.y1();
                if (section == null || uid == null || uid.isEmpty() || protectedUids.contains(uid)
                        || !shown.add(uid)) {
                    addText(rows, MusicDedupe.display(track), false);
                    continue;
                }
                CheckBox choice = new CheckBox(rows.getContext());
                int seconds = Math.max(0, track.h);
                styleChoice(choice, String.format(Locale.ROOT, "%s · %d:%02d · id %s",
                        MusicDedupe.display(track), seconds / 60, seconds % 60, uid));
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
        delete.setText("Удалить выбранные (" + count + ")");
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
        MusicDedupeDeletion.remove(selected.entrySet().iterator(), () -> generation == viewGeneration,
                message -> {
                    deleting = false;
                    status.setText(message + ". Чтобы обновить отчёт, нажмите «Найти повторы».");
                    updateControls();
                });
    }

    private void clearResults() {
        removalChoices.clear();
        delete = null;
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
    }

    private void updateControls() {
        boolean ready = work == null && !deleting && account > 0;
        for (int i = 0; i < source.getChildCount(); i++) {
            source.getChildAt(i).setEnabled(ready);
        }
        for (CheckBox check : playlists.values()) {
            check.setEnabled(ready);
        }
        find.setEnabled(ready && !selection().isEmpty());
        progress.setVisibility(work == null && !deleting ? View.GONE : View.VISIBLE);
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
