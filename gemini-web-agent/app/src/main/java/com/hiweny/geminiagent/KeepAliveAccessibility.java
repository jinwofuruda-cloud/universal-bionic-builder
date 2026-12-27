package com.hiweny.geminiagent;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.view.accessibility.AccessibilityEvent;


public class KeepAliveAccessibility extends AccessibilityService {
    private long lastCheck = 0L;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        AccessibilityServiceInfo info = new AccessibilityServiceInfo();
        info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED | AccessibilityEvent.TYPE_WINDOWS_CHANGED;
        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC;
        info.flags = AccessibilityServiceInfo.DEFAULT;
        info.notificationTimeout = 300;
        setServiceInfo(info);
        ensureService();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        long now = System.currentTimeMillis();
        if (now - lastCheck < 15000L) return;
        lastCheck = now;
        ensureService();
    }

    private void ensureService() {
        try {
            if (!Util.prefs(this).getBoolean("service_enabled", false)) return;
            boolean needStart = !ApiService.serviceRunning;
            if (!needStart && ApiService.lastPingOk > 0
                    && System.currentTimeMillis() - ApiService.lastPingOk > 180000L) {
                needStart = true;
            }
            if (needStart) {
                Util.log("Keep-alive aksesibilitas: layanan berhenti/macet, memulai ulang");
                ApiService.start(this);
            }
            KeepAlive.scheduleHeartbeat(this);
        } catch (Exception e) {
            Util.log("Galat keep-alive aksesibilitas: " + e.getMessage());
        }
    }

    @Override
    public void onInterrupt() {}
}
