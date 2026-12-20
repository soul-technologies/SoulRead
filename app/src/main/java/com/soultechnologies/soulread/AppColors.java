package com.soultechnologies.soulread;

import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;

/** Theme color palette supporting both Soul Read Dark and Clean Light modes. */
final class AppColors {
    final int bg;
    final int surface;
    final int card;
    final int cardBorder;
    final int text;
    final int muted;
    final int gold;
    final int goldText;
    final int teal;
    final int danger;
    final int busyOverlay;
    final int ripple;
    final int selectedCard;
    final boolean light;

    private AppColors(int bg, int surface, int card, int cardBorder, int text, int muted,
                      int gold, int goldText, int teal, int danger, int busyOverlay,
                      int ripple, int selectedCard, boolean light) {
        this.bg = bg;
        this.surface = surface;
        this.card = card;
        this.cardBorder = cardBorder;
        this.text = text;
        this.muted = muted;
        this.gold = gold;
        this.goldText = goldText;
        this.teal = teal;
        this.danger = danger;
        this.busyOverlay = busyOverlay;
        this.ripple = ripple;
        this.selectedCard = selectedCard;
        this.light = light;
    }

    static AppColors dark() {
        return new AppColors(
                0xFF0B1220, // bg
                0xFF10192B, // surface
                0xFF15202F, // card
                0xFF223247, // cardBorder
                0xFFE9EEF5, // text
                0xFF8FA0B5, // muted
                0xFFF2B441, // gold
                0xFF0B1220, // goldText
                0xFF48D1BE, // teal
                0xFFFF6B6B, // danger
                0xE60B1220, // busyOverlay
                0x33F2B441, // ripple
                0xFF1E324A, // selectedCard
                false
        );
    }

    static AppColors light() {
        return new AppColors(
                0xFFF4F6FA, // bg
                0xFFFFFFFF, // surface
                0xFFFFFFFF, // card
                0xFFD8E0EC, // cardBorder
                0xFF121C2D, // text
                0xFF5B6B82, // muted
                0xFFD49218, // gold
                0xFFFFFFFF, // goldText
                0xFF0E9F8E, // teal
                0xFFD64545, // danger
                0xE6F4F6FA, // busyOverlay
                0x22D49218, // ripple
                0xFFFFF3DC, // selectedCard
                true
        );
    }

    static AppColors of(boolean light) {
        return light ? light() : dark();
    }

    Drawable cardBg(boolean selected, int radiusPx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(selected ? selectedCard : card);
        gd.setCornerRadius(radiusPx);
        gd.setStroke(selected ? 3 : 1, selected ? gold : cardBorder);
        return new RippleDrawable(ColorStateList.valueOf(ripple), gd, gd);
    }

    Drawable goldButtonBg(int radiusPx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(gold);
        gd.setCornerRadius(radiusPx);
        return new RippleDrawable(ColorStateList.valueOf(0x33000000), gd, gd);
    }

    Drawable chipBg(boolean active, int radiusPx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(active ? gold : surface);
        gd.setCornerRadius(radiusPx);
        gd.setStroke(1, active ? gold : cardBorder);
        return new RippleDrawable(ColorStateList.valueOf(ripple), gd, gd);
    }

    Drawable inputBg(int radiusPx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(surface);
        gd.setCornerRadius(radiusPx);
        gd.setStroke(1, cardBorder);
        return gd;
    }

    Drawable dangerButtonBg(int radiusPx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(danger);
        gd.setCornerRadius(radiusPx);
        return new RippleDrawable(ColorStateList.valueOf(0x33000000), gd, gd);
    }
}
