package com.example.pp.core.orchestrator.screentime;

import static com.example.pp.core.constants.AppConstants.SCREEN_WORKER;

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
import com.example.pp.data.local.entity.BackgroundJobLog;
import com.example.pp.data.local.entity.TaskDefinition;
import com.example.pp.data.repository.ScreenTimeRepository;
import com.example.pp.utils.DateUtils;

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

        KeyguardManager km = (KeyguardManager) context.getSystemService(Context.KEYGUARD_SERVICE);
        boolean isLocked = km != null && km.isKeyguardLocked();
        if (isLocked) return;

        long sessionStart = prefManager.getLong(AppConstants.KEY_SCREEN_SESSION_START, 0);
        long lastMilestone = prefManager.getInt(AppConstants.KEY_SCREEN_LAST_MILESTONE, 0);
        long now = System.currentTimeMillis();

        if (sessionStart == 0 || sessionStart > now || (now - sessionStart) > (24 * 60 * 60 * 1000L)) {
            sessionStart = now;
            lastMilestone = 0;
            prefManager.putLong(AppConstants.KEY_SCREEN_SESSION_START, sessionStart);
            prefManager.putInt(AppConstants.KEY_SCREEN_LAST_MILESTONE, 0);
            Log.d(TAG, "Continuous active screen session initialized.");
        }

        long elapsed = now - sessionStart;
        int milestone = (int) (elapsed / AppConstants.SCREEN_BREAK_INTERVAL_MS);

        if (milestone >= 1 && milestone > lastMilestone) {
            checkAndTriggerBreakNotification(context);
        } else {
            long nextTriggerTime = sessionStart + ((long) (milestone + 1) * AppConstants.SCREEN_BREAK_INTERVAL_MS);
            scheduleBreakAlarm(context, nextTriggerTime);
            Log.d(TAG, "Continuous break alarm set for next milestone at " + nextTriggerTime);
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

    public static void checkAndTriggerBreakNotification(Context context) {
        PreferenceManager prefManager = PreferenceManager.getInstance(context);
        boolean isEnabled = prefManager.getBoolean(AppConstants.KEY_SCREEN_TIME_ENABLED, true);
        if (!isEnabled) return;

        long now = System.currentTimeMillis();
        long sessionStartTime = prefManager.getLong(AppConstants.KEY_SCREEN_SESSION_START, 0);

        if (sessionStartTime == 0) {
            Log.d(TAG, "Break check ignored: session is not active.");
            return;
        }

        long elapsedMillis = now - sessionStartTime;
        int milestone = (int) (elapsedMillis / AppConstants.SCREEN_BREAK_INTERVAL_MS);
        int lastMilestone = prefManager.getInt(AppConstants.KEY_SCREEN_LAST_MILESTONE, 0);

        if (milestone >= 1 && milestone > lastMilestone) {
            // ATOMIC UPDATE: update lastMilestone BEFORE posting notification to prevent double triggers
            prefManager.putInt(AppConstants.KEY_SCREEN_LAST_MILESTONE, milestone);

            Log.i(TAG, "Break Alarm Fired! Session active for milestone: " + milestone + " (" + elapsedMillis + "ms)");

            AppExecutors.getInstance().diskIO().execute(() -> {
                PPApplication app = (PPApplication) context.getApplicationContext();
                ScreenTimeRepository repo = app.getScreenTimeRepository();

                long startOfDay = DateUtils.getStartOfDay(now);
                repo.syncScreenTimeSync(startOfDay, now);
                Long todayTotal = repo.getTodayTotalScreenTimeSync(startOfDay);
                long todayTotalMillis = (todayTotal != null) ? todayTotal : 0L;

                // Show Notification with elapsed time & today's total
                ScreenTimeNotificationHelper.showBreakNotification(context, elapsedMillis, todayTotalMillis);

                // Log to Background Job Logs
                BackgroundJobLog screenLog = new BackgroundJobLog(
                        TAG + "_" + DateUtils.convertTimestampintoHH_MM_SS_String(System.currentTimeMillis()),
                        SCREEN_WORKER,
                        "BREAK FIRED",
                        "Running since @ " + DateUtils.convertTimestampIntoHoursAndMinutes(elapsedMillis),
                        "Continuous alert (" + (milestone * 20) + "m active). Today's total: " + DateUtils.convertTimestampIntoHoursAndMinutes(todayTotalMillis),
                        System.currentTimeMillis()
                );
                app.getBackgroundJobLogRepository().mergeDuplicateDailyWorkerLog(screenLog);
            });

            // Schedule alarm for next 20-minute boundary while session is still active
            long nextTriggerTime = sessionStartTime + ((long) (milestone + 1) * AppConstants.SCREEN_BREAK_INTERVAL_MS);
            scheduleBreakAlarm(context, nextTriggerTime);
        }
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

        try {
            if (alarmManager.canScheduleExactAlarms()) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent);
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent);
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to schedule exact break alarm. Falling back to non-exact alarm.", e);
            alarmManager.set(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent);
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
