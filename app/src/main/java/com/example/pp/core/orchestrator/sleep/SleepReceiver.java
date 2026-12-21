package com.example.pp.core.orchestrator.sleep;

import static com.example.pp.core.constants.AppConstants.SLEEP_TARGET_HOUR;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;

import androidx.core.app.RemoteInput;

import com.example.pp.PPApplication;
import com.example.pp.core.constants.AppConstants;
import com.example.pp.core.enums.TaskType;
import com.example.pp.core.task.AppExecutors;
import com.example.pp.data.local.entity.SleepEntity;
import com.example.pp.data.local.entity.TaskDefinition;
import com.example.pp.data.local.entity.TaskState;
import com.example.pp.data.repository.SleepRepository;
import com.example.pp.data.repository.TaskRepository;

import java.util.concurrent.TimeUnit;

public class SleepReceiver extends BroadcastReceiver {
    private static final String TAG = "SleepReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        String reason = intent.getStringExtra("REASON");
        if (reason == null) reason = "Unknown trigger";
        
        Log.i(TAG, "onReceive: " + action + " | Reason: " + reason);
        SleepScheduler.logOperation(context, "SUCCESS", reason, "Action: " + action + " | Reason: " + reason);

        if (SleepNotificationHelper.ACTION_START_SLEEP.equals(action)) {
            handleStartSleep(context);
        } else if (SleepNotificationHelper.ACTION_STOP_SLEEP.equals(action)) {
            handleStopSleep(context);
        } else if (SleepNotificationHelper.ACTION_DELAY_REASON.equals(action)) {
            handleDelayReason(context, intent);
        } else if (AppConstants.ACTION_SLEEP_ALARM.equals(action)) {
            handleAlarmTrigger(context, reason);
        }
    }

    private void handleStartSleep(Context context) {
        AppExecutors.getInstance().diskIO().execute(() -> {
            SleepRepository sleepRepo = ((PPApplication) context.getApplicationContext()).getSleepRepository();
            long now = System.currentTimeMillis();
            long targetWakeTime = sleepRepo.getLatestTargetWakeTime();

            sleepRepo.startSleep(now, targetWakeTime);
            SleepNotificationHelper.cancelNotification(context);

            // Update Task State for the Wake-up trigger
            long bedtime = targetWakeTime - TimeUnit.HOURS.toMillis(SLEEP_TARGET_HOUR);
            long nextRunTime = calculateNextRunTime("GOOD_NIGHT", bedtime, now);
            updateTaskState(context, nextRunTime);

            // Recalculate will cancel nudges and ensure wake up trigger is set
            SleepScheduler.schedule(context, null);
        });
    }

    private void handleStopSleep(Context context) {
        AppExecutors.getInstance().diskIO().execute(() -> {
            SleepRepository sleepRepo = ((PPApplication) context.getApplicationContext()).getSleepRepository();
            long now = System.currentTimeMillis();
            sleepRepo.stopSleep(now);
            SleepNotificationHelper.cancelNotification(context);

            // Calculate next day's bedtime for Task State
            long targetWakeTime = sleepRepo.getLatestTargetWakeTime();
            long bedtime = targetWakeTime - TimeUnit.HOURS.toMillis(SLEEP_TARGET_HOUR);
            long nextRunTime = calculateNextRunTime("GOOD_MORNING", bedtime, now);
            updateTaskState(context, nextRunTime);

            // Step 3: User accepted Good Morning / Stopped sleep. Reschedule Step 1 alarms for next cycle.
            SleepScheduler.schedule(context, null);
        });
    }

    private void handleAlarmTrigger(Context context, String reason) {
        AppExecutors.getInstance().diskIO().execute(() -> {
            SleepRepository sleepRepo = ((PPApplication) context.getApplicationContext()).getSleepRepository();
            SleepEntity lastSleep = sleepRepo.getLastSleepSync();
            long now = System.currentTimeMillis();

            if (lastSleep != null && lastSleep.startTime != 0 && lastSleep.endTime == 0) {
                // User is sleeping
                if (reason.contains("Wake up trigger")) {
                    SleepNotificationHelper.showWakeUpNotification(context);
                    long targetWakeTime = sleepRepo.getLatestTargetWakeTime();
                    long bedtime = targetWakeTime - TimeUnit.HOURS.toMillis(SLEEP_TARGET_HOUR);
                    long nextRunTime = calculateNextRunTime(reason, bedtime, now);
                    updateTaskState(context, nextRunTime);
                } else {
                    // Ignore reminders/nudges if user is already sleeping
                    Log.d(TAG, "User sleeping, ignoring: " + reason);
                }
            } else {
                // User is awake (or pending)
                long targetWakeTime = sleepRepo.getLatestTargetWakeTime();

                long bedtime = targetWakeTime - TimeUnit.HOURS.toMillis(AppConstants.SLEEP_TARGET_HOUR);
                
                if (now < bedtime) {
                    // Reminder
                    long diff = bedtime - now;
                    long minutes = TimeUnit.MILLISECONDS.toMinutes(diff);
                    String msg = "Only " + minutes + "m left until bedtime.";
                    // Good Night button is available when close to bedtime (<= 30m).
                    // Non-dismissible (isOngoing = true) only when Good Night button is available; otherwise dismissible (isOngoing = false).
                    boolean showBedButton = minutes <= 30;
                    SleepNotificationHelper.showBedtimeReminder(context, msg, showBedButton, true, showBedButton);
                    
                    long nextRunTime = calculateNextRunTime(reason, bedtime, now);
                    updateTaskState(context, nextRunTime);
                } else {
                    // Overdue / nudge
                    long potentialMillis = Math.max(0, targetWakeTime - now);
                    int potentialPercent = (int) (potentialMillis * 100 / TimeUnit.HOURS.toMillis(AppConstants.SLEEP_TARGET_HOUR));
                    
                    String msg;
                    if (reason.contains("target")) {
                        msg = "It's Bedtime! Your current potential is " + potentialPercent + "%.";
                    } else {
                        msg = "Still awake? Time's slipping! Current potential: " + potentialPercent + "%";
                    }
//                   isOngoing = true, making the notification persistent. It will remain in the notification drawer until the "Good Night" button is pressed (which calls cancelNotification)
                    SleepNotificationHelper.showBedtimeReminder(context, msg, true, true, true);
                    
                    long nextRunTime = calculateNextRunTime(reason, bedtime, now);
                    updateTaskState(context, nextRunTime);
                }

                // Schedule next single alarm in sequence to save battery
                SleepScheduler.schedule(context, null);
            }
        });
    }

    private void handleDelayReason(Context context, Intent intent) {
        Bundle remoteInput = RemoteInput.getResultsFromIntent(intent);
        if (remoteInput != null) {
            CharSequence reason = remoteInput.getCharSequence(SleepNotificationHelper.KEY_TEXT_REPLY);
            if (reason != null) {
                String reasonStr = reason.toString().trim();
                SleepRepository sleepRepo = ((PPApplication) context.getApplicationContext()).getSleepRepository();
                sleepRepo.updateDelayReason(System.currentTimeMillis(), reasonStr);

                // Update notification to show success
                SleepNotificationHelper.showBedtimeReminder(context, "Reason saved: " + reasonStr, true, false, true);
            }
        }
    }

    private long calculateNextRunTime(String reason, long bedtime, long now) {
        if (reason.contains("2H")) {
            return bedtime - TimeUnit.HOURS.toMillis(1);
        } else if (reason.contains("1H")) {
            return bedtime - TimeUnit.MINUTES.toMillis(30);
        } else if (reason.contains("30m")) {
            return bedtime - TimeUnit.MINUTES.toMillis(10);
        } else if (reason.contains("10m")) {
            return bedtime;
        } else if (reason.contains("target") || reason.contains("nudge")) {
            // Calculate next fixed nudge slot for Task State consistency
            long interval = TimeUnit.MINUTES.toMillis(30);
            long elapsedSinceBedtime = Math.max(0, now - bedtime);
            long nextNudgeOffset = ((elapsedSinceBedtime / interval) + 1) * interval;
            return bedtime + nextNudgeOffset;
        } else if (reason.contains("Wake up trigger") || reason.contains("GOOD_MORNING")){
            // After waking up, the next expected run is the start of the next cycle (2H reminder)
            return bedtime - TimeUnit.HOURS.toMillis(2);
        } else if (reason.contains("GOOD_NIGHT")) {
            // After starting sleep, the next expected run is the wake-up trigger (TargetWake - 1H)
            // Note: targetWake = bedtime + SLEEP_TARGET_HOUR
            return bedtime + TimeUnit.HOURS.toMillis(SLEEP_TARGET_HOUR - 1);
        }
        return 0;
    }

    private void updateTaskState(Context context, long nextRunTime) {
        TaskRepository repo = ((PPApplication) context.getApplicationContext()).getTaskRepository();
        TaskDefinition def = repo.getDefinitionByType(TaskType.SLEEP_REMINDER);
        if (def != null) {
            TaskState state = repo.getStateForTask(def.getTaskId());
            if (state != null) {
                state.setLastRunTime(System.currentTimeMillis());
                if (nextRunTime > 0) {
                    state.setNextRunTime(nextRunTime);
                }
                repo.updateState(state);
            }
        }
    }
}
