package com.example.pp.features.screentime.service;

import android.app.KeyguardManager;
import android.app.Notification;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import com.example.pp.PPApplication;
import com.example.pp.core.orchestrator.screentime.ScreenTimeScheduler;
import com.example.pp.utils.DateUtils;
import com.example.pp.utils.ScreenUtils;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

public class ScreenTrackingService extends NotificationListenerService {
    private static final String TAG = "ScreenTrackingService";
    private static final int MAX_CACHE_SIZE = 200;

    private final Set<String> excludedPackages = new HashSet<>();
    private final Map<String, Boolean> recentNotifications = Collections.synchronizedMap(
            new LinkedHashMap<>(MAX_CACHE_SIZE, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > MAX_CACHE_SIZE;
                }
            }
    );

    private BroadcastReceiver screenStateReceiver;

    @Override
    public void onCreate() {
        super.onCreate();
        refreshExcludedPackages();
    }

    private void refreshExcludedPackages() {
        excludedPackages.clear();
        excludedPackages.addAll(ScreenUtils.getLauncherPackages(this));
//        excludedPackages.add(getPackageName()); // Ignore self notifications
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        Log.i(TAG, "NotificationListenerService Connected.");
        refreshExcludedPackages();
        registerScreenReceiver();
    }

    @Override
    public void onListenerDisconnected() {
        super.onListenerDisconnected();
        Log.i(TAG, "NotificationListenerService Disconnected.");
        unregisterScreenReceiver();
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) return;

        String pkg = sbn.getPackageName();
        if (pkg == null || isExcludedPackage(pkg)) return;

        Notification notification = sbn.getNotification();
        if (notification != null && (notification.flags & Notification.FLAG_GROUP_SUMMARY) != 0) {
            return; // Ignore group summaries
        }

        String dedupeKey = sbn.getKey() + "_" + sbn.getPostTime();
        if (recentNotifications.containsKey(dedupeKey)) {
            return; // Already processed
        }
        recentNotifications.put(dedupeKey, true);

        long hourStart = DateUtils.getStartOfHour(sbn.getPostTime());
        try {
            PPApplication app = (PPApplication) getApplicationContext();
            app.getScreenTimeRepository().incrementNotificationCount(pkg, hourStart);
        } catch (Exception e) {
            Log.e(TAG, "Error incrementing notification count for " + pkg, e);
        }
    }

    private boolean isExcludedPackage(String packageName) {
        return excludedPackages.contains(packageName) ||
               packageName.toLowerCase().contains("launcher") || // Remove any system app monitoring
                packageName.toLowerCase().contains("dailer"); // Remove the phone call from screen time monitoring
    }

    private void registerScreenReceiver() {
        if (screenStateReceiver != null) return;

        screenStateReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null || intent.getAction() == null) return;

                String action = intent.getAction();
                Log.d(TAG, "ScreenStateReceiver action: " + action);

                if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                    ScreenTimeScheduler.onScreenPaused(context);
                } else if (Intent.ACTION_USER_PRESENT.equals(action)) {
                    ScreenTimeScheduler.onScreenResumed(context);
                } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                    KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
                    boolean isLocked = km != null && km.isKeyguardLocked();
                    if (!isLocked) {
                        ScreenTimeScheduler.onScreenResumed(context);
                    }
                }
            }
        };

        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        registerReceiver(screenStateReceiver, filter);
    }

    private void unregisterScreenReceiver() {
        if (screenStateReceiver != null) {
            try {
                unregisterReceiver(screenStateReceiver);
            } catch (Exception ignored) {}
            screenStateReceiver = null;
        }
    }

    @Override
    public void onDestroy() {
        unregisterScreenReceiver();
        super.onDestroy();
    }
}
