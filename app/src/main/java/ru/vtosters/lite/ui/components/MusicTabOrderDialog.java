// SPDX-License-Identifier: MIT
package ru.vtosters.lite.ui.components;

import android.content.Context;
import android.content.res.ColorStateList;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.vk.core.dialogs.alert.VkAlertDialog;
import com.vtosters.lite.R;

import java.util.List;

import ru.vtosters.hooks.other.ThemesUtils;
import ru.vtosters.lite.music.wave.MusicTabOrder;
import ru.vtosters.lite.utils.AndroidUtils;
import ru.vtosters.lite.utils.LifecycleUtils;

import static ru.vtosters.lite.utils.AndroidUtils.dp2px;

public final class MusicTabOrderDialog {
    private static final String TITLE = "Верхние вкладки музыки";

    private MusicTabOrderDialog() {
    }

    public static void show(Context context) {
        List<MusicTabOrder.Tab> order = MusicTabOrder.available();
        VkAlertDialog.Builder dialog = new VkAlertDialog.Builder(context).setTitle(TITLE);
        if (order.isEmpty()) {
            dialog.setMessage("Откройте «Музыку», чтобы загрузить список вкладок.")
                    .setPositiveButton(android.R.string.ok, null).show();
            return;
        }

        TabAdapter adapter = new TabAdapter(order);
        RecyclerView list = new RecyclerView(context) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                // The dialog initially measures wrap-content children with AT_MOST.
                if (MeasureSpec.getMode(widthSpec) == MeasureSpec.AT_MOST) {
                    widthSpec = MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthSpec), MeasureSpec.EXACTLY);
                }
                super.onMeasure(widthSpec, heightSpec);
            }
        };
        list.setLayoutManager(new LinearLayoutManager(context));
        list.setAdapter(adapter);
        new ItemTouchHelper(new ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP | ItemTouchHelper.DOWN, 0) {
            @Override
            public boolean onMove(@NonNull RecyclerView recycler, @NonNull RecyclerView.ViewHolder from,
                                  @NonNull RecyclerView.ViewHolder to) {
                return adapter.move(from.getAdapterPosition(), to.getAdapterPosition());
            }

            @Override
            public void onSwiped(@NonNull RecyclerView.ViewHolder holder, int direction) {
            }
        }).attachToRecyclerView(list);
        FrameLayout content = new FrameLayout(context);
        int availableHeight = context.getResources().getConfiguration().screenHeightDp;
        int height = Math.min(availableHeight / 2, Math.min(390, 54 * order.size()));
        content.addView(list, new FrameLayout.LayoutParams(-1, dp2px(height)));
        dialog.setView(content)
                .setPositiveButton(R.string.save, (v, which) -> apply(MusicTabOrder.save(order)))
                .setNeutralButton(R.string.reset, (v, which) -> apply(MusicTabOrder.reset()))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private static void apply(boolean saved) {
        if (saved) {
            LifecycleUtils.restartApplication();
        } else {
            AndroidUtils.sendToast("Не удалось сохранить порядок вкладок");
        }
    }

    private static final class TabAdapter extends RecyclerView.Adapter<TabRow> {
        private final List<MusicTabOrder.Tab> tabs;

        TabAdapter(List<MusicTabOrder.Tab> tabs) {
            this.tabs = tabs;
        }

        @NonNull
        @Override
        public TabRow onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            TabRow holder = new TabRow(new FrameLayout(parent.getContext()));
            holder.up.setOnClickListener(v -> moveBy(holder, -1));
            holder.down.setOnClickListener(v -> moveBy(holder, 1));
            return holder;
        }

        @Override
        public void onBindViewHolder(@NonNull TabRow holder, int position) {
            String title = tabs.get(position).title;
            holder.title.setText(title);
            holder.up.setContentDescription("Переместить «" + title + "» выше");
            holder.down.setContentDescription("Переместить «" + title + "» ниже");
            holder.up.setEnabled(position > 0);
            holder.down.setEnabled(position < tabs.size() - 1);
        }

        @Override
        public int getItemCount() {
            return tabs.size();
        }

        private void moveBy(TabRow holder, int direction) {
            int position = holder.getAdapterPosition();
            if (position != RecyclerView.NO_POSITION) {
                move(position, position + direction);
            }
        }

        private boolean move(int from, int to) {
            if (from < 0 || from >= tabs.size() || to < 0 || to >= tabs.size() || from == to) {
                return false;
            }
            tabs.add(to, tabs.remove(from));
            notifyItemMoved(from, to);
            notifyItemChanged(0);
            notifyItemChanged(tabs.size() - 1);
            return true;
        }
    }

    private static final class TabRow extends RecyclerView.ViewHolder {
        final TextView title;
        final Button up;
        final Button down;

        TabRow(FrameLayout row) {
            super(row);
            Context context = row.getContext();
            row.setMinimumHeight(dp2px(52));
            row.setPaddingRelative(dp2px(16), 0, dp2px(8), 0);
            row.setLayoutParams(new RecyclerView.LayoutParams(-1, -2));
            title = new TextView(context);
            title.setTextColor(ThemesUtils.getTextAttr());
            title.setTextSize(16);
            var titleParams = new FrameLayout.LayoutParams(-1, -2, Gravity.START | Gravity.CENTER_VERTICAL);
            titleParams.setMarginEnd(dp2px(96));
            row.addView(title, titleParams);
            up = arrow(context, "↑");
            down = arrow(context, "↓");
            var upParams = new FrameLayout.LayoutParams(dp2px(48), dp2px(48), Gravity.END | Gravity.CENTER_VERTICAL);
            upParams.setMarginEnd(dp2px(48));
            row.addView(up, upParams);
            row.addView(down, new FrameLayout.LayoutParams(dp2px(48), dp2px(48), Gravity.END | Gravity.CENTER_VERTICAL));
        }

        private static Button arrow(Context context, String symbol) {
            Button button = new Button(context, null, android.R.attr.borderlessButtonStyle);
            button.setText(symbol);
            button.setTextColor(new ColorStateList(
                    new int[][]{{android.R.attr.state_enabled}, {}},
                    new int[]{ThemesUtils.getTextAttr(), ThemesUtils.getSTextAttr()}));
            button.setTextSize(22);
            button.setPadding(0, 0, 0, 0);
            return button;
        }
    }
}
