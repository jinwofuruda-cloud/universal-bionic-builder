package com.hiweny.geminiagent;

import android.content.Context;

/**
 * Modern dark monochrome theme with crisp white/gray accents,
 * high-contrast typography, and clean panel surfaces.
 */
final class Theme {
    final boolean dark;

    private Theme(boolean dark) { this.dark = dark; }

    static Theme of(Context ctx) {
        // Default to modern dark monochrome UI regardless of system mode
        return new Theme(true);
    }

    int bg() { return 0xFF0A0A0B; }
    int headerBg() { return 0xFF111113; }
    int cardBg() { return 0xFF161619; }
    int text() { return 0xFFF4F4F5; }
    int textSub() { return 0xFFA1A1AA; }
    int accent() { return 0xFFFFFFFF; }
    int accentSoft() { return 0x1FFFFFFF; }
    int divider() { return 0xFF27272A; }
    int btnBg() { return 0xFF1E1E22; }
    int btnStroke() { return 0xFF3F3F46; }
    int green() { return 0xFFE4E4E7; }
    int red() { return 0xFFA1A1AA; }
    int amber() { return 0xFFD4D4D8; }
}
