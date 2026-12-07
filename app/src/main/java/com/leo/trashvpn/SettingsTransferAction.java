package com.leo.trashvpn;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.TextView;

/** Text action that keeps its touch target when it becomes an icon-only retry button. */
@SuppressLint("ViewConstructor")
final class SettingsTransferAction extends FrameLayout {
    private final TextView label;
    private final HomeStyle.Symbol retry;
    private final CharSequence retryName;
    private final Drawable normal, failed;
    private boolean showingRetry;

    SettingsTransferAction(Context context,HomeStyle style,int title,int retryTitle,Runnable click) {
        super(context);
        CharSequence actionName=context.getText(title);
        retryName=context.getText(retryTitle);
        normal=background(style.orange,style.selected);
        failed=background(style.error,style.errorBackground);
        setMinimumHeight(dp(48));
        setMinimumWidth(dp(48));
        setFocusable(true);
        setOnClickListener(v->click.run());
        label=new TextView(context);
        label.setText(actionName);
        label.setTextSize(13);
        label.setTextColor(style.orange);
        label.setTypeface(Typeface.DEFAULT,Typeface.BOLD);
        label.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        addView(label,new LayoutParams(-2,-2,Gravity.CENTER));
        retry=new HomeStyle.Symbol(context,HomeStyle.Symbol.Kind.RETRY,style,style.error);
        retry.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        addView(retry,new LayoutParams(dp(21),dp(21),Gravity.CENTER));
        applyBackground(normal);
        setContentDescription(actionName);
        retry.setVisibility(GONE);
    }
    void setActionText(int title) {
        CharSequence name=getContext().getText(title);
        if(TextUtils.equals(label.getText(),name)) return;
        label.setText(name);
        if(!showingRetry) setContentDescription(name);
    }
    void render(boolean busy,boolean error) {
        setEnabled(!busy);
        setAlpha(busy?.45f:1f);
        if(showingRetry==error) return;
        showingRetry=error;
        label.setVisibility(error?INVISIBLE:VISIBLE);
        retry.setVisibility(error?VISIBLE:GONE);
        applyBackground(error?failed:normal);
        setContentDescription(error?retryName:label.getText());
    }
    @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        info.setClassName(Button.class.getName());
    }
    private Drawable background(int ink,int fill) {
        RippleDrawable pill=new RippleDrawable(ColorStateList.valueOf((ink&0xffffff)|0x28000000),
                HomeStyle.shape(fill,dp(17)),null);
        return new InsetDrawable(pill,0,dp(7),0,dp(7));
    }
    private void applyBackground(Drawable shape) {
        setBackground(shape);
        setPaddingRelative(dp(11),dp(9),dp(11),dp(9));
    }
    private int dp(int value) { return Math.round(value*getResources().getDisplayMetrics().density); }
}
