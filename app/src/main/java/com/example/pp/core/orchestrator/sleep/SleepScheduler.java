package com.example.pp.core.orchestrator.sleep;

import static com.example.pp.core.constants.AppConstants.SLEEP_TARGET_HOUR;
import static com.example.pp.core.constants.AppConstants.SLEEP_WORKER;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.example.pp.PPApplication;
import com.example.pp.core.constants.AppConstants;
import com.example.pp.core.enums.TaskType;
import com.example.pp.core.task.AppExecutors;
import com.example.pp.data.local.entity.BackgroundJobLog;
import com.example.pp.data.local.entity.SleepEntity;
import com.example.pp.data.local.entity.TaskDefinition;
import com.example.pp.data.repository.SleepRepository;
import com.example.pp.data.repository.TaskRepository;
import com.example.pp.domain.model.SleepAlarmSpecification;
import com.example.pp.utils.DateUtils;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

public class SleepScheduler {
    private static final String TAG = "SleepScheduler";
    private static final SimpleDateFormat timeFormat = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());

    /**
     * Entry point from the Task Engine / SystemTaskScheduler to the sleep.
     */
    public static void schedule(Context context, TaskDefinition def) {
        AppExecutors.getInstance().diskIO().execute(() -> {
            TaskDefinition taskDef = def;
            if (taskDef == null) {
                TaskRepository taskRepo = ((PPApplication) context.getApplicationContext()).getTaskRepository();
                taskDef = taskRepo.getDefinitionByType(TaskType.SLEEP_REMINDER);
            }

            // Skip if task is disabled to save battery and avoid unrequested alarms
            if (taskDef == null || !taskDef.isEnabled()) {
                Log.i(TAG, "Sleep monitoring is disabled. Skipping schedule.");
                return;
            }

            Log.i(TAG, "Scheduling Sleep Monitor task.");

            // Always start with a clean slate
            cancelAllAlarms(context);
            calculateAndSetNextAlarm(context, taskDef.getTaskId());
        });
    }

    public static void cancel(Context context) {
        cancelAllAlarms(context);
    }

    public static void cancelAllAlarms(Context context) {
        cancelAlarm(context, AppConstants.RC_SLEEP_TARGET);
        cancelAlarm(context, AppConstants.RC_SLEEP_NUDGE);
        cancelAlarm(context, AppConstants.RC_SLEEP_REMINDER_2H);
        cancelAlarm(context, AppConstants.RC_SLEEP_REMINDER_1H);
        cancelAlarm(context, AppConstants.RC_SLEEP_REMINDER_30M);
        cancelAlarm(context, AppConstants.RC_SLEEP_REMINDER_10M);
        cancelAlarm(context, AppConstants.RC_SLEEP_WAKEUP);
        logOperation(context, "CANCEL", "All Sleep Reminders", "Previous sleep alarms cancelled for rescheduling.");
    }

    private static void calculateAndSetNextAlarm(Context context, String taskId) {
        SleepRepository sleepRepo = ((PPApplication) context.getApplicationContext()).getSleepRepository();
        SleepEntity lastSleep = sleepRepo.getLastSleepSync();
        
        long now = System.currentTimeMillis();
        long targetWakeTime = sleepRepo.getLatestTargetWakeTime();
        long bedtime = targetWakeTime - TimeUnit.HOURS.toMillis(SLEEP_TARGET_HOUR);

        if (lastSleep != null && lastSleep.startTime != 0 && lastSleep.endTime == 0) {
            // CASE: User is currently sleeping.
            // Ensure Wake Up trigger is set.
            long wakeTriggerTime = targetWakeTime - TimeUnit.HOURS.toMillis(1);
            if (wakeTriggerTime > now) {
                setNativeAlarm(context, wakeTriggerTime, taskId, AppConstants.RC_SLEEP_WAKEUP, "Wake up trigger @" + timeFormat.format(new Date(wakeTriggerTime)));
            }
        } else {
            // CASE: User is awake (startTime == 0).
            // Schedule alarms ONE BY ONE to save battery.
            // Find the immediate next upcoming reminder/nudge event.
            SleepAlarmSpecification[] specs = new SleepAlarmSpecification[] {
                new SleepAlarmSpecification(bedtime - TimeUnit.HOURS.toMillis(2), AppConstants.RC_SLEEP_REMINDER_2H, "2H reminder @ " + timeFormat.format(new Date(bedtime - TimeUnit.HOURS.toMillis(2)))),
                new SleepAlarmSpecification(bedtime - TimeUnit.HOURS.toMillis(1), AppConstants.RC_SLEEP_REMINDER_1H, "1H reminder @ " + timeFormat.format(new Date(bedtime - TimeUnit.HOURS.toMillis(1)))),
                new SleepAlarmSpecification(bedtime - TimeUnit.MINUTES.toMillis(30), AppConstants.RC_SLEEP_REMINDER_30M, "30m reminder @ " + timeFormat.format(new Date(bedtime - TimeUnit.MINUTES.toMillis(30)))),
                new SleepAlarmSpecification(bedtime - TimeUnit.MINUTES.toMillis(10), AppConstants.RC_SLEEP_REMINDER_10M, "10m reminder @ " + timeFormat.format(new Date(bedtime - TimeUnit.MINUTES.toMillis(10)))),
                new SleepAlarmSpecification(bedtime, AppConstants.RC_SLEEP_TARGET, "Bedtime target @ " + timeFormat.format(new Date(bedtime)))
            };

            for (SleepAlarmSpecification spec : specs) {
                if (spec.getTime() > now) {
                    setNativeAlarm(context, spec.getTime(), taskId, spec.getRequestCode(), spec.getReason());
                    return; // Only schedule the immediate next alarm to conserve battery
                }
            }

            // If all reminders and bedtime target have passed and user is still awake, schedule the next nudge.
            if (now >= bedtime) {
                // If we are past bedtime and not sleeping, schedule a nudge.
                // Calculate next 30m slot from bedtime.
                long interval = TimeUnit.MINUTES.toMillis(30);
                long elapsedSinceBedtime = Math.max(0, now - bedtime);
                long nextNudgeOffset = ((elapsedSinceBedtime / interval) + 1) * interval;
                long nudgeTime = bedtime + nextNudgeOffset;

                setNativeAlarm(context, nudgeTime, taskId, AppConstants.RC_SLEEP_NUDGE, "Bedtime nudge @ " + timeFormat.format(new Date(nudgeTime)));
            }
        }
    }

    private static void setNativeAlarm(Context context, long timeMillis, String taskId, int requestCode, String reason) {
        AlarmManager alarmManager = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        Intent intent = new Intent(context, SleepReceiver.class);
        intent.setAction(AppConstants.ACTION_SLEEP_ALARM);
        intent.putExtra("TASK_ID", taskId);
        intent.putExtra("REASON", reason);
        
        PendingIntent pendingIntent = PendingIntent.getBroadcast(
                context, 
                requestCode, 
                intent, 
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        if (alarmManager != null) {
            alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, timeMillis, pendingIntent);
            Log.i(TAG, "Alarm set: " + reason + " for " + new Date(timeMillis));
            logOperation(context, "SCHEDULE", reason, "Alarm set for " + new Date(timeMillis));
        }
    }

    public static void cancelAlarm(Context context, int requestCode) {
        AlarmManager alarmManager = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        Intent intent = new Intent(context, SleepReceiver.class);
        intent.setAction(AppConstants.ACTION_SLEEP_ALARM);
        PendingIntent pendingIntent = PendingIntent.getBroadcast(
                context, 
                requestCode, 
                intent, 
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
        if (alarmManager != null) {
            alarmManager.cancel(pendingIntent);
        }
    }

    public static void logOperation(Context context, String status, String step, String message) {
        BackgroundJobLog log = new BackgroundJobLog(
                TAG + "_" + DateUtils.convertTimestampintoHH_MM_SS_String(System.currentTimeMillis()),
                SLEEP_WORKER,
                status,
                step,
                message,
                System.currentTimeMillis()
        );
        AppExecutors.getInstance().diskIO().execute(() -> {
            ((PPApplication) context.getApplicationContext())
                .getBackgroundJobLogRepository()
                .mergeDuplicateDailyWorkerLog(log);
        });
    }
}
