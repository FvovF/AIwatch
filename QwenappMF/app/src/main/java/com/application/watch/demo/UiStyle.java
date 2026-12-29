package com.application.watch.demo;

import android.app.Activity;
import android.content.res.Configuration;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Shared Material 3 sizing and accessibility for the existing Views screens. */
final class UiStyle {
    private UiStyle() {}

    static void apply(Activity activity, int maxWidthDp) {
        ViewGroup content = activity.findViewById(android.R.id.content);
        if (content == null || content.getChildCount() == 0) return;
        View root = content.getChildAt(0);
        // Constrain reading width on tablets; recompute after window resizing.
        content.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int width = Math.min(r - l, dp(activity, maxWidthDp));
            FrameLayout.LayoutParams p = (FrameLayout.LayoutParams) root.getLayoutParams();
            if (width > 0 && p.width != width) {
                p.width = width;
                p.gravity = Gravity.CENTER_HORIZONTAL;
                root.setLayoutParams(p);
            }
        });
        tune(root, activity);
        if (Build.VERSION.SDK_INT >= 26) {
            boolean dark = (activity.getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
            View decor = activity.getWindow().getDecorView();
            int flags = decor.getSystemUiVisibility();
            decor.setSystemUiVisibility(dark
                    ? flags & ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                    : flags | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }
    }

    private static void tune(View view, Activity activity) {
        if (view instanceof EditText) {
            EditText field = (EditText) view;
            field.setTextSize(16);
            field.setMinHeight(dp(activity, 56));
        } else if (view instanceof Button) {
            // Wrap translated labels and large system fonts rather than clipping them.
            ViewGroup.LayoutParams p = view.getLayoutParams();
            p.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            view.setLayoutParams(p);
            view.setMinimumHeight(dp(activity, 56));
            view.setPadding(dp(activity, 24), dp(activity, 12), dp(activity, 24), dp(activity, 12));
        }
        if (view.isClickable()) {
            view.setFocusable(true);
            if (view instanceof LinearLayout) {
                view.setPadding(view.getPaddingLeft(), Math.max(view.getPaddingTop(), dp(activity, 12)),
                        view.getPaddingRight(), Math.max(view.getPaddingBottom(), dp(activity, 12)));
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) tune(group.getChildAt(i), activity);
        }
    }

    private static int dp(Activity activity, int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
