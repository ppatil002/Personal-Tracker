package com.example.pp.features.backup.worker;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.work.Data;
import androidx.work.WorkerParameters;

import com.example.pp.BuildConfig;
import com.example.pp.core.orchestrator.BaseFeatureWorker;
import com.example.pp.data.remote.GoogleDriveClient;

import java.io.File;

public class CloudDownloadWorker extends BaseFeatureWorker {

    public CloudDownloadWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        String inputFileName = getInputData().getString("REMOTE_FILE_NAME");

        try {
            GoogleDriveClient driveClient = GoogleDriveClient.getInstance(getApplicationContext());
            if (!driveClient.authorizeSync(getApplicationContext())) {
                updateLog("FAILED", "DOWNLOAD_ERROR", "Google Drive not authorized.");
                return Result.failure();
            }

            String remoteName;
            if (inputFileName == null || inputFileName.trim().isEmpty() || "LATEST".equalsIgnoreCase(inputFileName)) {
                com.google.api.services.drive.model.File latestFile = driveClient.getLatestModifiedFile();
                if (latestFile == null) {
                    updateLog("FAILED", "DOWNLOAD_ERROR", "No backup files found on Google Drive.");
                    return Result.failure();
                }
                remoteName = latestFile.getName();
                updateLog("RUNNING", "DOWNLOADING", "Found latest backup on Drive: " + remoteName);
            } else {
                remoteName = inputFileName;
                updateLog("RUNNING", "DOWNLOADING", "Pulling encrypted payload from Google Drive: " + remoteName);
            }

            File backupDir = new File(getApplicationContext().getExternalFilesDir(null), BuildConfig.BACKUP_PATH);

            if (!backupDir.exists()) {
                backupDir.mkdirs();
            }

            File localFile = new File(backupDir, "downloaded_" + remoteName);
            driveClient.downloadFile(remoteName, localFile);

            updateLog("SUCCESS", "DOWNLOAD_COMPLETE", "Backup downloaded to: " + localFile.getAbsolutePath());
            Data outputData = new Data.Builder()
                    .putString("ENCRYPTED_FILE_PATH", localFile.getAbsolutePath())
                    .build();
            return Result.success(outputData);

        } catch (Exception e) {
            updateLog("FAILED", "DOWNLOAD_ERROR", "Critical download error: " + e.getMessage());
            return Result.failure();
        }
    }
}
