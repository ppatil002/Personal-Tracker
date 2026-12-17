package com.example.pp.core.orchestrator.screentime;

import android.app.AlarmManager;
import android.app.KeyguardManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;

import com.example.pp.PPApplication;
import com.example.pp.core.constants.AppConstants;
import com.example.pp.core.enums.TaskType;
import com.example.pp.core.preferences.PreferenceManager;
import com.example.pp.core.task.AppExecutors;
import com.example.pp.data.local.entity.TaskDefinition;

import java.util.concurrent.TimeUnit;

public class ScreenTimeScheduler {
    private static final String TAG = "ScreenTimeScheduler";

    public static void schedule(Context context, @Nullable TaskDefinition def) {
        AppExecutors.getInstance().diskIO().execute(() -> {
            TaskDefinition taskDef = def;
            if (taskDef == null) {
                taskDef = ((PPApplication) context.getApplicationContext()).getTaskRepository().getDefinitionByType(com.example.pp.core.enums.TaskType.SCREEN_TIME_SYNC);
            }

            if (taskDef != null && !taskDef.isEnabled()) {
                Log.i(TAG, "Screen time tracking is disabled. Skipping schedule.");
                return;
            }

            Log.d(TAG, "Scheduling Screen Time Sync Fallback");

            // Enable tracking in preferences
            PreferenceManager.getInstance(context).putBoolean(AppConstants.KEY_SCREEN_TIME_ENABLED, true);

            // If screen is currently interactive and unlocked, start active session tracking
            KeyguardManager km = (KeyguardManager) context.getSystemService(Context.KEYGUARD_SERVICE);
            boolean isLocked = km != null && km.isKeyguardLocked();
            if (!isLocked) {
                onScreenResumed(context);
            }

            Constraints constraints = new Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
                    .setRequiresBatteryNotLow(false)
                    .build();

            long interval = (taskDef != null && taskDef.getRepeatInterval() > 0) ? taskDef.getRepeatInterval() : 15;
            String taskId = (taskDef != null) ? taskDef.getTaskId() : "SCREENTIME_TASK_001";

            PeriodicWorkRequest request = new PeriodicWorkRequest.Builder(
                    ScreenTimeSyncWorker.class,
                    interval,
                    TimeUnit.MINUTES
            )
                    .setConstraints(constraints)
                    .addTag(TaskType.SCREEN_TIME_SYNC.name())
                    .addTag(taskId)
                    .build();

            // Unique Periodic Work ensures only one fallback loop exists
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                    "SCREEN_TIME_SYNC_PERIODIC",
                    ExistingPeriodicWorkPolicy.KEEP,
                    request
            );
        });
    }

    public static void cancel(Context context) {
        Log.d(TAG, "Cancelling Screen Time Sync");
        
        // Disable tracking in preferences
        PreferenceManager.getInstance(context).putBoolean(AppConstants.KEY_SCREEN_TIME_ENABLED, false);

        onScreenPaused(context);

        WorkManager.getInstance(context).cancelUniqueWork("SCREEN_TIME_SYNC_PERIODIC");
        WorkManager.getInstance(context).cancelAllWorkByTag(TaskType.SCREEN_TIME_SYNC.name());
    }

    public static void onScreenResumed(Context context) {
        PreferenceManager prefManager = PreferenceManager.getInstance(context);
        boolean isEnabled = prefManager.getBoolean(AppConstants.KEY_SCREEN_TIME_ENABLED, true);
        if (!isEnabled) return;

        long sessionStart = prefManager.getLong(AppConstants.KEY_SCREEN_SESSION_START, 0);
        if (sessionStart == 0) {
            long now = System.currentTimeMillis();
            prefManager.putLong(AppConstants.KEY_SCREEN_SESSION_START, now);
            prefManager.putInt(AppConstants.KEY_SCREEN_LAST_MILESTONE, 0);
            scheduleBreakAlarm(context, now + AppConstants.SCREEN_BREAK_INTERVAL_MS);
            Log.d(TAG, "Continuous active screen session started. Alarm set for 20 minutes.");
        }
    }

    public static void onScreenPaused(Context context) {
        PreferenceManager prefManager = PreferenceManager.getInstance(context);
        cancelBreakAlarm(context);
        prefManager.putLong(AppConstants.KEY_SCREEN_SESSION_START, 0);
        prefManager.putInt(AppConstants.KEY_SCREEN_LAST_MILESTONE, 0);
        Log.d(TAG, "Continuous active screen session stopped.");
        runNow(context, "LOCK_TRIGGER");
    }

    public static void scheduleBreakAlarm(Context context, long triggerAtMillis) {
        AlarmManager alarmManager = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        Intent intent = new Intent(context, ScreenTimeReceiver.class);
        PendingIntent pendingIntent = PendingIntent.getBroadcast(
                context, 
                0, 
                intent, 
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        if (alarmManager != null) {
            AlarmManager.AlarmClockInfo info = new AlarmManager.AlarmClockInfo(triggerAtMillis, pendingIntent);
            alarmManager.setAlarmClock(info, pendingIntent);
        }
    }

    public static void cancelBreakAlarm(Context context) {
        AlarmManager alarmManager = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        Intent intent = new Intent(context, ScreenTimeReceiver.class);
        PendingIntent pendingIntent = PendingIntent.getBroadcast(
                context, 
                0, 
                intent, 
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
        if (alarmManager != null) {
            alarmManager.cancel(pendingIntent);
        }
    }

    public static void runNow(Context context, String taskId) {
        Log.d(TAG, "Triggering Immediate Screen Time Sync for task: " + taskId);
        OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(ScreenTimeSyncWorker.class)
                .addTag(TaskType.SCREEN_TIME_SYNC.name())
                .addTag(taskId)
                .build();

        // Unique Work ensures that rapid lock/unlock events don't spawn multiple workers
        WorkManager.getInstance(context).enqueueUniqueWork(
                "SCREEN_TIME_SYNC_NOW",
                ExistingWorkPolicy.REPLACE,
                request
        );
    }
}
