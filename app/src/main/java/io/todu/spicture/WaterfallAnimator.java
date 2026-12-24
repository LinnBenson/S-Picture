package io.todu.spicture;

import androidx.recyclerview.widget.DefaultItemAnimator;
import androidx.recyclerview.widget.RecyclerView.ViewHolder;

/** 位移和增删沿用列表动画，卡片高度变化时以上沿为基准同步过渡。 */
final class WaterfallAnimator extends DefaultItemAnimator {
    @Override public boolean animatePersistence(ViewHolder holder, ItemHolderInfo before, ItemHolderInfo after) {
        resize(holder, before, after);
        return super.animatePersistence(holder, before, after);
    }

    @Override public boolean animateChange(ViewHolder oldHolder, ViewHolder newHolder,
            ItemHolderInfo before, ItemHolderInfo after) {
        if (oldHolder == newHolder && after != null) resize(newHolder, before, after);
        return super.animateChange(oldHolder, newHolder, before, after);
    }

    private void resize(ViewHolder holder, ItemHolderInfo before, ItemHolderInfo after) {
        int oldHeight = before.bottom - before.top;
        int height = after.bottom - after.top;
        if (holder.itemView instanceof WaterfallTile tile && oldHeight != height)
            tile.animateHeight(oldHeight, height, getMoveDuration());
    }
}
