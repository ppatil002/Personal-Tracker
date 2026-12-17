package com.example.pp.core.orchestrator.screentime;

import static com.example.pp.core.constants.AppConstants.SCREEN_WORKER;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.example.pp.PPApplication;
import com.example.pp.core.constants.AppConstants;
import com.example.pp.core.preferences.PreferenceManager;
import com.example.pp.core.task.AppExecutors;
import com.example.pp.data.local.entity.BackgroundJobLog;
import com.example.pp.data.repository.ScreenTimeRepository;
import com.example.pp.utils.DateUtils;

public class ScreenTimeReceiver extends BroadcastReceiver {
    private static final String TAG = "ScreenTimeReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        long now = System.currentTimeMillis();
        PreferenceManager prefManager = PreferenceManager.getInstance(context);
        long sessionStartTime = prefManager.getLong(AppConstants.KEY_SCREEN_SESSION_START, 0);

        if (sessionStartTime == 0) {
            Log.d(TAG, "Alarm fired but session is not active. Ignoring.");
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
            ScreenTimeScheduler.scheduleBreakAlarm(context, nextTriggerTime);
        }
    }
}
