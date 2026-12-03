// SPDX-License-Identifier: MIT
package ru.vtosters.hooks.music;

import android.view.View;
import android.view.ViewGroup;

import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.RecyclerView;

import com.vk.music.player.PlayerTrack;
import com.vk.music.ui.track.adapters.MusicPlayerTrackListAdapter;
import com.vk.music.view.w.PlayerTrackDraggingCallback;
import com.vtosters.lite.audio.player.SmartShuffleQueueBridge;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

import ru.vtosters.lite.core.guard.HookGuard;

final class QueueDragHook extends ItemTouchHelper.Callback {
    private static final String TAG = "QueueDragHook";
    private final PlayerTrackDraggingCallback nativeDrag;
    private final MusicPlayerTrackListAdapter adapter;
    private String currentUuid;
    private String movingUuid;
    private List<PlayerTrack> originalOrder;
    private int origin;
    private int destination;

    private QueueDragHook(PlayerTrackDraggingCallback nativeDrag, MusicPlayerTrackListAdapter adapter) {
        this.nativeDrag = nativeDrag;
        this.adapter = adapter;
    }

    static void install(View view) {
        if (view instanceof RecyclerView) {
            RecyclerView list = (RecyclerView) view;
            if (list.getAdapter() instanceof MusicPlayerTrackListAdapter) {
                HookGuard.safe(TAG, () -> replaceCallback(list));
            }
            return;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                install(group.getChildAt(i));
            }
        }
    }

    private static void replaceCallback(RecyclerView list) {
        for (int i = 0; i < list.getItemDecorationCount(); i++) {
            if (!(list.getItemDecorationAt(i) instanceof ItemTouchHelper)) {
                continue;
            }
            try {
                Field callback = ItemTouchHelper.class.getDeclaredField("mCallback");
                callback.setAccessible(true);
                Object existing = callback.get(list.getItemDecorationAt(i));
                if (existing instanceof PlayerTrackDraggingCallback) {
                    callback.set(list.getItemDecorationAt(i), new QueueDragHook(
                            (PlayerTrackDraggingCallback) existing, (MusicPlayerTrackListAdapter) list.getAdapter()));
                }
            } catch (ReflectiveOperationException error) {
                throw new IllegalStateException("Queue drag callback unavailable", error);
            }
            return;
        }
    }

    @Override
    public int getMovementFlags(RecyclerView list, RecyclerView.ViewHolder holder) {
        PlayerTrack current = SmartShuffleQueueBridge.current();
        return current != null && holder.getAdapterPosition() > current.u1()
                ? nativeDrag.getMovementFlags(list, holder) : 0;
    }

    @Override
    public boolean onMove(RecyclerView list, RecyclerView.ViewHolder source, RecyclerView.ViewHolder target) {
        return HookGuard.safe(TAG, false, () -> {
            PlayerTrack current = SmartShuffleQueueBridge.current();
            List<PlayerTrack> tracks = adapter.f();
            int from = source.getAdapterPosition();
            int to = target.getAdapterPosition();
            if (current == null || from <= current.u1() || to <= current.u1()
                    || from >= tracks.size() || to >= tracks.size() || from == to
                    || (originalOrder != null && (originalOrder.size() != tracks.size()
                    || !currentUuid.equals(current.v1()) || !movingUuid.equals(tracks.get(from).v1())))) {
                return false;
            }
            if (originalOrder == null) {
                originalOrder = new ArrayList<>(tracks);
                currentUuid = current.v1();
                movingUuid = tracks.get(from).v1();
                origin = from;
            }
            destination = to;
            tracks.add(to, tracks.remove(from));
            adapter.notifyItemMoved(from, to);
            return true;
        });
    }

    @Override
    public void onSelectedChanged(RecyclerView.ViewHolder holder, int actionState) {
        HookGuard.safe(TAG, () -> {
            nativeDrag.onSelectedChanged(holder, actionState);
            if (actionState != ItemTouchHelper.ACTION_STATE_IDLE || originalOrder == null) {
                return;
            }
            List<PlayerTrack> original = originalOrder;
            originalOrder = null;
            List<PlayerTrack> preview = adapter.f();
            if (origin != destination && preview.size() == original.size()
                    && movingUuid.equals(preview.get(destination).v1())
                    && !SmartShuffleQueueBridge.move(movingUuid, original.get(destination).v1(), currentUuid)) {
                adapter.setItems(SmartShuffleQueueBridge.queue());
            }
        });
    }

    @Override
    public boolean isItemViewSwipeEnabled() {
        return false;
    }

    @Override
    public void onSwiped(RecyclerView.ViewHolder holder, int direction) {
    }
}
