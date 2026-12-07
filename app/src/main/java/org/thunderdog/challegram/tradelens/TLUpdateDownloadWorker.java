/*
 * This file is a part of TradeLens Connect, an unofficial Telegram client derived from Telegram X
 * Copyright © 2014 (tgx-android@pm.me)
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */
package org.thunderdog.challegram.tradelens;

import android.content.Context;
import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.work.Constraints;
import androidx.work.Data;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import org.thunderdog.challegram.Log;

import java.util.UUID;

/**
 * Owns the update APK download as a WorkManager job, so that backgrounding the app or having its
 * process killed no longer interrupts it: WorkManager restarts the job and the partial file in
 * {@code files/updates/} is resumed with an HTTP {@code Range} request.
 *
 * <p>The manifest fields travel in the input data, and download progress is published with
 * {@link #setProgressAsync(Data)}, which WorkManager persists. That persisted progress is what lets
 * a freshly created {@code AppUpdater} show the banner at the right position again.
 */
public class TLUpdateDownloadWorker extends Worker {
  /** Unique work name of the single APK download. */
  public static final String UNIQUE_WORK_NAME = "tradelens-update";
  private static final String VERSION_TAG_PREFIX = UNIQUE_WORK_NAME + ":";
  // Every enqueue gets its own tag. WorkManager keeps the finished attempts of a unique work name,
  // so the run tag is how the caller tells the job it just started from a cancelled or failed one.
  private static final String RUN_TAG_PREFIX = UNIQUE_WORK_NAME + "-run:";

  public static final String KEY_VERSION_CODE = "version_code";
  public static final String KEY_VERSION_NAME = "version_name";
  public static final String KEY_APK_URL = "apk_url";
  public static final String KEY_SHA256 = "sha256";
  public static final String KEY_SIZE = "size";
  public static final String KEY_CHANGELOG = "changelog";
  public static final String KEY_CRITICAL = "critical";
  public static final String KEY_DOWNLOADED_BYTES = "downloaded_bytes";
  public static final String KEY_TOTAL_BYTES = "total_bytes";

  private static final long PROGRESS_INTERVAL_MS = 500L;

  public TLUpdateDownloadWorker (@NonNull Context context, @NonNull WorkerParameters workerParams) {
    super(context, workerParams);
  }

  public static String tagForVersion (int versionCode) {
    return VERSION_TAG_PREFIX + versionCode;
  }

  private static String tagForRun (String runId) {
    return RUN_TAG_PREFIX + runId;
  }

  /** The id of the run that produced this job, or {@code null} when it is not one of our jobs. */
  public static @Nullable String runIdFromTags (@NonNull Iterable<String> tags) {
    for (String tag : tags) {
      if (tag.startsWith(RUN_TAG_PREFIX)) {
        return tag.substring(RUN_TAG_PREFIX.length());
      }
    }
    return null;
  }

  /** The version this job downloads, encoded in its tag, or {@code 0} when it is not one of our jobs. */
  public static int versionCodeFromTags (@NonNull Iterable<String> tags) {
    for (String tag : tags) {
      if (tag.startsWith(VERSION_TAG_PREFIX)) {
        try {
          return Integer.parseInt(tag.substring(VERSION_TAG_PREFIX.length()));
        } catch (NumberFormatException ignored) { }
      }
    }
    return 0;
  }

  /**
   * Starts or resumes the download. An already running job for the same update is replaced.
   *
   * @return the run id of the enqueued job, to identify its later state changes.
   */
  public static String enqueue (Context context, TLUpdateChecker.Info info) {
    final String runId = UUID.randomUUID().toString();
    OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(TLUpdateDownloadWorker.class)
      .setConstraints(new Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build())
      .setInputData(new Data.Builder()
        .putInt(KEY_VERSION_CODE, info.versionCode)
        .putString(KEY_VERSION_NAME, info.versionName)
        .putString(KEY_APK_URL, info.apkUrl)
        .putString(KEY_SHA256, info.sha256)
        .putLong(KEY_SIZE, info.size)
        .putString(KEY_CHANGELOG, info.changelog)
        .putBoolean(KEY_CRITICAL, info.critical)
        .build())
      .addTag(UNIQUE_WORK_NAME)
      .addTag(tagForVersion(info.versionCode))
      .addTag(tagForRun(runId))
      .build();
    WorkManager.getInstance(context).enqueueUniqueWork(UNIQUE_WORK_NAME, ExistingWorkPolicy.REPLACE, request);
    return runId;
  }

  /** Stops the job. The partial file stays on disk, so the next attempt resumes from where it stopped. */
  public static void cancel (Context context) {
    WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_WORK_NAME);
  }

  private static Data progressData (TLUpdateChecker.Info info, long downloadedBytes, long totalBytes) {
    return new Data.Builder()
      .putInt(KEY_VERSION_CODE, info.versionCode)
      .putLong(KEY_DOWNLOADED_BYTES, downloadedBytes)
      .putLong(KEY_TOTAL_BYTES, totalBytes)
      .build();
  }

  private static @Nullable TLUpdateChecker.Info infoFromInput (@NonNull Data data) {
    int versionCode = data.getInt(KEY_VERSION_CODE, 0);
    String apkUrl = data.getString(KEY_APK_URL);
    String sha256 = data.getString(KEY_SHA256);
    if (versionCode <= 0 || apkUrl == null || sha256 == null) {
      return null;
    }
    String versionName = data.getString(KEY_VERSION_NAME);
    String changelog = data.getString(KEY_CHANGELOG);
    return new TLUpdateChecker.Info(
      versionCode,
      versionName != null ? versionName : "",
      apkUrl,
      sha256,
      Math.max(0L, data.getLong(KEY_SIZE, 0L)),
      changelog != null ? changelog : "",
      data.getBoolean(KEY_CRITICAL, false)
    );
  }

  @NonNull
  @Override
  public Result doWork () {
    final TLUpdateChecker.Info info = infoFromInput(getInputData());
    if (info == null) {
      return Result.failure();
    }
    final Context context = getApplicationContext();
    setProgressAsync(progressData(info, TLUpdateDownloader.downloadedSize(context, info), info.size));
    final long[] lastProgressPost = {0L};
    String error = TLUpdateDownloader.download(context, info, (downloadedBytes, totalBytes) -> {
      long now = SystemClock.elapsedRealtime();
      if (now - lastProgressPost[0] < PROGRESS_INTERVAL_MS) {
        return;
      }
      lastProgressPost[0] = now;
      setProgressAsync(progressData(info, downloadedBytes, totalBytes));
    }, this::isStopped);
    if (error == null) {
      return Result.success();
    }
    if (!"cancelled".equals(error)) {
      Log.i("TradeLens update download failed: %s", error);
    }
    if ("network".equals(error) && getRunAttemptCount() < 3) {
      // The partial file is kept, so the retry continues instead of starting over.
      return Result.retry();
    }
    return Result.failure();
  }
}
