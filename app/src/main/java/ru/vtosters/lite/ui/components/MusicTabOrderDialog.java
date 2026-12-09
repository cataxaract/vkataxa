// SPDX-License-Identifier: MIT
package ru.vtosters.lite.ui.components;

import android.content.Context;
import android.text.TextUtils;
import android.view.View;
import android.widget.TextView;

import androidx.core.view.ViewCompat;
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.vtosters.lite.R;

import java.util.ArrayList;
import java.util.List;

import ru.vtosters.hooks.other.ThemesUtils;
import ru.vtosters.lite.music.wave.MusicTabOrder;
import ru.vtosters.lite.ui.adapters.CategorizedAdapter;
import ru.vtosters.lite.utils.AndroidUtils;
import ru.vtosters.lite.utils.LifecycleUtils;

import static ru.vtosters.lite.utils.AndroidUtils.dp2px;

public final class MusicTabOrderDialog {
    private MusicTabOrderDialog() {
    }

    public static String savedOrderSummary() {
        List<MusicTabOrder.Tab> tabs = MusicTabOrder.available();
        MusicTabOrder.separateHidden(tabs);
        return tabs.isEmpty() ? "Откройте «Музыку», чтобы загрузить вкладки" : orderLabel(tabs);
    }

    private static String orderLabel(List<MusicTabOrder.Tab> tabs) {
        List<String> titles = new ArrayList<>(tabs.size());
        for (MusicTabOrder.Tab tab : tabs) {
            titles.add(tab.title);
        }
        return TextUtils.join(" · ", titles);
    }

    public static View editor(Context context, List<MusicTabOrder.Tab> order, List<MusicTabOrder.Tab> hidden) {
        if (order.isEmpty()) {
            TextView empty = new TextView(context);
            empty.setText("Откройте «Музыку», чтобы загрузить вкладки.");
            empty.setPadding(dp2px(16), dp2px(16), dp2px(16), dp2px(16));
            empty.setTextColor(ThemesUtils.getTextAttr());
            return empty;
        }

        CategorizedAdapter<MusicTabOrder.Tab> adapter = new CategorizedAdapter<>(order, hidden, (holder, position) -> {
            MusicTabOrder.Tab tab = position <= order.size() ? order.get(position - 1)
                    : hidden.get(position - order.size() - 2);
            holder.bindMovingItem(R.drawable.ic_music_outline_28, tab.title);
        }) {
            @Override
            public boolean onItemMove(int from, int to) {
                int count = order.size();
                if (from <= 0 || from == count + 1 || from >= getItemCount()
                        || to <= 0 || to >= getItemCount() || from == to) return false;
                boolean visible = from <= count;
                boolean targetVisible = to <= count || (!visible && to == count + 1);
                if (visible && !targetVisible && count == 1) return false;
                List<MusicTabOrder.Tab> source = visible ? order : hidden;
                List<MusicTabOrder.Tab> target = targetVisible ? order : hidden;
                MusicTabOrder.Tab tab = source.remove(visible ? from - 1 : from - count - 2);
                int index = Math.min(target.size(), targetVisible ? to - 1 : Math.max(0, to - count - 2));
                target.add(index, tab);
                notifyItemMoved(from, targetVisible ? index + 1 : order.size() + index + 2);
                return true;
            }

            @Override
            public void onItemDismiss(int position) {
                if (position <= 0 || position >= getItemCount() || position == order.size() + 1) return;
                if (position == 1 && order.size() == 1) {
                    notifyItemChanged(position);
                    AndroidUtils.sendToast("Оставьте хотя бы одну музыкальную вкладку");
                    return;
                }
                super.onItemDismiss(position);
            }
        };
        RecyclerView list = new RecyclerView(context);
        list.setLayoutManager(new LinearLayoutManager(context));
        list.setAdapter(adapter);
        list.setHasFixedSize(true);
        new ItemTouchHelper(new ItemMovingCallback(adapter)).attachToRecyclerView(list);
        list.addOnChildAttachStateChangeListener(new RecyclerView.OnChildAttachStateChangeListener() {
            @Override
            public void onChildViewAttachedToWindow(View view) {
                RecyclerView.ViewHolder holder = list.getChildViewHolder(view);
                if (holder.getItemViewType() != CategorizedAdapter.MOVING_ITEM) {
                    return;
                }
                ViewCompat.addAccessibilityAction(view, "Переместить выше", (v, args) -> {
                    int position = holder.getAdapterPosition();
                    return adapter.onItemMove(position, position - 1);
                });
                ViewCompat.addAccessibilityAction(view, "Изменить видимость", (v, args) -> {
                    adapter.onItemDismiss(holder.getAdapterPosition());
                    return true;
                });
                ViewCompat.addAccessibilityAction(view, "Переместить ниже", (v, args) -> {
                    int position = holder.getAdapterPosition();
                    return adapter.onItemMove(position, position + 1);
                });
            }

            @Override
            public void onChildViewDetachedFromWindow(View view) {
            }
        });
        return list;
    }

    public static void apply(boolean saved) {
        if (saved) {
            LifecycleUtils.restartApplication();
        } else {
            AndroidUtils.sendToast("Не удалось сохранить порядок вкладок");
        }
    }
}
