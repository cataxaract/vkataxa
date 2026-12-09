package ru.vtosters.lite.ui.fragments;

import android.os.Bundle;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.annotation.CallSuper;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import com.vtosters.lite.R;
import ru.vtosters.hooks.other.ThemesUtils;
import ru.vtosters.lite.music.wave.MusicTabOrder;
import ru.vtosters.lite.themes.hooks.TextViewHook;
import ru.vtosters.lite.ui.adapters.CategorizedAdapter;
import ru.vtosters.lite.ui.components.DockBarEditorManager;
import ru.vtosters.lite.ui.components.ItemMovingCallback;
import ru.vtosters.lite.ui.components.MusicTabOrderDialog;
import ru.vtosters.lite.utils.LayoutUtils;

import static ru.vtosters.lite.utils.AndroidUtils.dp2px;
import static ru.vtosters.lite.utils.LifecycleUtils.restartApplication;

public class DockBarEditorFragment extends BaseToolbarFragment {

    @CallSuper
    @Override
    public View onCreateContent(@NonNull LayoutInflater inflater, @Nullable Bundle bundle) {
        boolean home = getArguments() != null && getArguments().getBoolean("home_sections")
                && ru.vtosters.lite.core.flags.FeatureFlags.isEnabled(
                        ru.vtosters.lite.core.flags.FeatureFlags.Flag.MUSIC_HOME_SECTIONS);
        var sections = home ? new ru.vtosters.lite.music.wave.MusicHomeSections() : null;
        if (home) setTitle("Разделы Главной");
        else setTitle(R.string.dockbar_editor);

        var content = new FrameLayout(getContext());

        var container = new LinearLayout(getContext());
        container.setOrientation(LinearLayout.VERTICAL);
        content.addView(container, LayoutUtils.createFrame(-1, -1));

        var buttonsContainer = new LinearLayout(getContext());
        buttonsContainer.setPadding(
                dp2px(13),
                dp2px(10),
                dp2px(13),
                dp2px(10)
        );
        container.addView(buttonsContainer, LayoutUtils.createLinear(-1, -2));

        var manager = DockBarEditorManager.getInstance();

        var save = new TextView(new ContextThemeWrapper(getContext(), R.style.VKUIButton_Primary));
        save.setText(requireContext().getString(R.string.save));
        save.setOnClickListener(v -> {
            if (home) { MusicTabOrderDialog.apply(sections.save(false)); return; }
            manager.save();
            restartApplication();
        });

        new TextViewHook().inject(save, 0, false);

        var saveParams = LayoutUtils.createLinear(0, -2);
        saveParams.weight = 1.0f;
        buttonsContainer.addView(save, saveParams);

        var divider = new View(getContext());
        buttonsContainer.addView(divider, LayoutUtils.createLinear(dp2px(10), 0));

        var reset = new TextView(new ContextThemeWrapper(getContext(), R.style.VKUIButton_Primary));
        reset.setText(requireContext().getString(R.string.reset));
        reset.setOnClickListener(v -> {
            if (home) { MusicTabOrderDialog.apply(sections.save(true)); return; }
            DockBarEditorManager.getInstance().reset();
            restartApplication();
        });

        var resetParams = LayoutUtils.createLinear(0, -2);
        resetParams.weight = 1.0f;
        buttonsContainer.addView(reset, resetParams);

        var adapter = new CategorizedAdapter<>(manager.getSelectedTabs(), manager.getDisabledTabs(), (holder, pos) -> {
            var tab = pos <= manager.getSelectedTabs().size()
                    ? manager.getSelectedTabs().get(pos - 1)
                    : manager.getDisabledTabs().get(pos - manager.getSelectedTabs().size() - 2);
            holder.bindMovingItem(tab.iconID, tab.titleID);
        });
        adapter.setMinAndMaxCounts(DockBarEditorManager.MIN_SELECTED_TABS, DockBarEditorManager.MAX_SELECTED_TABS);
        adapter.setExceptions(
                DockBarEditorManager.getTabByTag("tab_profile"),
                DockBarEditorManager.getTabByTag("")/*settings*/);

        var recyclerView = new RecyclerView(requireContext());
        recyclerView.setLayoutManager(new LinearLayoutManager(getContext()));
        CategorizedAdapter<?> activeAdapter = adapter;
        if (home) {
            activeAdapter = new CategorizedAdapter<>(sections.visible, sections.hidden, (holder, position) -> {
                int count = sections.visible.size();
                String id = position <= count ? sections.visible.get(position - 1)
                        : sections.hidden.get(position - count - 2);
                holder.bindMovingItem(R.drawable.ic_music_outline_28, sections.label(id));
            }) {
                @Override
                public boolean onItemMove(int from, int to) {
                    int count = sections.visible.size();
                    if (from <= 0 || from == count + 1 || to <= 0 || from == to
                            || from >= getItemCount() || to >= getItemCount()) return false;
                    boolean wasVisible = from <= count;
                    boolean nowVisible = to <= count || (to == count + 1 && !wasVisible);
                    var before = wasVisible ? sections.visible : sections.hidden;
                    var after = nowVisible ? sections.visible : sections.hidden;
                    String item = before.remove(wasVisible ? from - 1 : from - count - 2);
                    int index = nowVisible ? to - 1 : Math.max(0, to - count - 2);
                    index = Math.min(index, after.size());
                    after.add(index, item);
                    notifyItemMoved(from, nowVisible ? index + 1 : sections.visible.size() + 2 + index);
                    return true;
                }
            };
        }
        recyclerView.setAdapter(activeAdapter);
        recyclerView.setHasFixedSize(true);
        var params = LayoutUtils.createLinear(-1, -1);
        params.gravity = Gravity.CENTER;
        container.addView(recyclerView, params);

        new ItemTouchHelper(new ItemMovingCallback(activeAdapter)).attachToRecyclerView(recyclerView);

        if (!home && MusicTabOrder.enabled()) {
            var tabs = new android.widget.TabHost(requireContext());
            var layout = new LinearLayout(requireContext());
            layout.setOrientation(LinearLayout.VERTICAL);
            tabs.addView(layout);
            var strip = new android.widget.TabWidget(requireContext());
            strip.setId(android.R.id.tabs);
            layout.addView(strip, LayoutUtils.createLinear(-1, -2));
            container.removeView(buttonsContainer);
            layout.addView(buttonsContainer);
            var pages = new FrameLayout(requireContext());
            pages.setId(android.R.id.tabcontent);
            layout.addView(pages, new LinearLayout.LayoutParams(-1, 0, 1));
            tabs.setup();
            content.removeView(container);
            var order = MusicTabOrder.available();
            var hidden = MusicTabOrder.separateHidden(order);
            tabs.addTab(tabs.newTabSpec("bottom").setIndicator(tabLabel("Нижняя панель"))
                    .setContent(tag -> container));
            tabs.addTab(tabs.newTabSpec("music").setIndicator(tabLabel("Музыка"))
                    .setContent(tag -> MusicTabOrderDialog.editor(requireContext(), order, hidden)));
            tabs.setOnTabChangedListener(tag -> save.setEnabled(!"music".equals(tag) || !order.isEmpty()));
            save.setOnClickListener(v -> {
                if (tabs.getCurrentTab() == 1) MusicTabOrderDialog.apply(MusicTabOrder.save(order, hidden));
                else {
                    manager.save();
                    restartApplication();
                }
            });
            reset.setOnClickListener(v -> {
                if (tabs.getCurrentTab() == 1) MusicTabOrderDialog.apply(MusicTabOrder.reset());
                else {
                    manager.reset();
                    restartApplication();
                }
            });
            if (getArguments() != null && getArguments().getBoolean("music_page")) tabs.setCurrentTab(1);
            content.addView(tabs, LayoutUtils.createFrame(-1, -1));
        }
        return content;
    }

    private TextView tabLabel(String title) {
        TextView label = new TextView(requireContext());
        label.setText(title);
        label.setGravity(Gravity.CENTER);
        label.setMinHeight(dp2px(48));
        label.setTextSize(16);
        label.setTextColor(new android.content.res.ColorStateList(
                new int[][]{{android.R.attr.state_selected}, {}},
                new int[]{ThemesUtils.getAccentColor(), ThemesUtils.getTextAttr()}));
        return label;
    }
}
