package com.yadhu.lexicon;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;

/** Minimal wrapping layout: children flow left to right and wrap to new rows. Used for chips. */
final class FlowLayout extends ViewGroup {

    private int hGap;
    private int vGap;

    FlowLayout(Context context) {
        super(context);
    }

    void setGaps(int horizontal, int vertical) {
        hGap = horizontal;
        vGap = vertical;
        requestLayout();
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int avail = MeasureSpec.getSize(widthSpec) - getPaddingLeft() - getPaddingRight();
        int childWidthSpec = MeasureSpec.makeMeasureSpec(Math.max(avail, 0), MeasureSpec.AT_MOST);
        int childHeightSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
        int x = 0;
        int y = 0;
        int rowHeight = 0;
        int used = 0;
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            if (child.getVisibility() == GONE) continue;
            child.measure(childWidthSpec, childHeightSpec);
            int w = child.getMeasuredWidth();
            int h = child.getMeasuredHeight();
            if (x > 0 && x + w > avail) {
                y += rowHeight + vGap;
                x = 0;
                rowHeight = 0;
            }
            x += w + hGap;
            used = Math.max(used, x - hGap);
            rowHeight = Math.max(rowHeight, h);
        }
        int height = y + rowHeight + getPaddingTop() + getPaddingBottom();
        setMeasuredDimension(
                resolveSize(used + getPaddingLeft() + getPaddingRight(), widthSpec),
                resolveSize(height, heightSpec));
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int avail = r - l - getPaddingLeft() - getPaddingRight();
        int x = 0;
        int y = 0;
        int rowHeight = 0;
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            if (child.getVisibility() == GONE) continue;
            int w = child.getMeasuredWidth();
            int h = child.getMeasuredHeight();
            if (x > 0 && x + w > avail) {
                y += rowHeight + vGap;
                x = 0;
                rowHeight = 0;
            }
            int left = getPaddingLeft() + x;
            int top = getPaddingTop() + y;
            child.layout(left, top, left + w, top + h);
            x += w + hGap;
            rowHeight = Math.max(rowHeight, h);
        }
    }
}
