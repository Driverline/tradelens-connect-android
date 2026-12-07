/*
 * This file is a part of Telegram X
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
package org.thunderdog.challegram.util;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.IntentSender;
import android.net.Uri;
import android.os.Build;
import android.widget.Toast;

import androidx.annotation.IntDef;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.Observer;
import androidx.work.Data;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;

import com.google.android.play.core.appupdate.AppUpdateInfo;
import com.google.android.play.core.appupdate.AppUpdateManager;
import com.google.android.play.core.appupdate.AppUpdateManagerFactory;
import com.google.android.play.core.install.InstallState;
import com.google.android.play.core.install.InstallStateUpdatedListener;
import com.google.android.play.core.install.model.ActivityResult;
import com.google.android.play.core.install.model.AppUpdateType;
import com.google.android.play.core.install.model.InstallErrorCode;
import com.google.android.play.core.install.model.InstallStatus;
import com.google.android.play.core.install.model.UpdateAvailability;

import org.drinkless.tdlib.TdApi;
import org.thunderdog.challegram.BaseActivity;
import org.thunderdog.challegram.BuildConfig;
import org.thunderdog.challegram.Log;
import org.thunderdog.challegram.R;
import org.thunderdog.challegram.core.Lang;
import org.thunderdog.challegram.data.TD;
import org.thunderdog.challegram.navigation.ViewController;
import org.thunderdog.challegram.telegram.ConnectionListener;
import org.thunderdog.challegram.telegram.FileUpdateListener;
import org.thunderdog.challegram.telegram.Tdlib;
import org.thunderdog.challegram.telegram.TdlibContext;
import org.thunderdog.challegram.tool.Intents;
import org.thunderdog.challegram.tool.Strings;
import org.thunderdog.challegram.tool.UI;
import org.thunderdog.challegram.unsorted.AppContext;
import org.thunderdog.challegram.tradelens.TLUpdateChecker;
import org.thunderdog.challegram.tradelens.TLUpdateDownloadWorker;
import org.thunderdog.challegram.tradelens.TLUpdateDownloader;
import org.thunderdog.challegram.unsorted.Settings;

import java.io.File;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import me.vkryl.android.AppInstallationUtil;
import me.vkryl.core.StringUtils;
import me.vkryl.core.lambda.RunnableBool;
import me.vkryl.core.reference.ReferenceList;
import tgx.td.Td;

public class AppUpdater implements InstallStateUpdatedListener, FileUpdateListener, ConnectionListener {
  public interface Listener {
    void onAppUpdateStateChanged (@State int state, @State int oldState, boolean isApk);
    default void onAppUpdateDownloadProgress (long bytesDownloaded, long totalBytesToDownload) { }
  }

  @Retention(RetentionPolicy.SOURCE)
  @IntDef({
    State.NONE,
    State.CHECKING,
    State.AVAILABLE,
    State.DOWNLOADING,
    State.READY_TO_INSTALL,
    State.INSTALLING
  })
  public @interface State {
    int NONE = 0; // No info whether there's an update
    int CHECKING = 1; // Checking whether there's any update
    int AVAILABLE = 2; // Available, but doing nothing
    int DOWNLOADING = 3; // Downloading an update
    int READY_TO_INSTALL = 4; // Update is downloaded and is ready to be installed
    int INSTALLING = 5;
  }

  @Retention(RetentionPolicy.SOURCE)
  @IntDef({
    FlowType.NONE,
    FlowType.TELEGRAM_CHANNEL,
    FlowType.GOOGLE_PLAY,
    FlowType.APK_URL
  })
  public @interface FlowType {
    int
      NONE = 0,
      TELEGRAM_CHANNEL = 1,
      GOOGLE_PLAY = 2,
      APK_URL = 3;
  }

  private static final int MAX_APK_URL_CHECK_FAILURES = 3;

  private final BaseActivity context;
  private final Context appContext;
  private final ReferenceList<Listener> listeners;

  private final AppUpdateManager googlePlayUpdateManager;
  private AppUpdateInfo googlePlayUpdateInfo;
  private boolean googlePlayFlowError;

  private boolean updateOffered;

  private long bytesDownloaded, totalBytesToDownload;
  @Nullable
  private String displayVersion, commit;
  @FlowType
  private int flowType;

  private boolean forceTelegramChannelFlow;
  private Tdlib telegramChannelTdlib;
  private Tdlib.UpdateFileInfo telegramChannelFile;

  // Hosted version.json flow (see TLUpdateChecker). It is preferred, and the Google Play / Telegram
  // channel flows above stay as fallbacks when the manifest is unavailable or has nothing newer.
  private int apkUrlCheckFailures;
  private boolean apkUrlFlowDisabled;
  private boolean bannerDismissed;
  @Nullable
  private TLUpdateChecker.Info apkUpdateInfo;

  // The download itself runs in TLUpdateDownloadWorker, so it survives the activity going to the
  // background and the process being killed. These fields mirror the job's persisted progress, which
  // is how the banner picks the download back up when the app is reopened.
  private final LiveData<List<WorkInfo>> apkDownloadWork;
  private final Observer<List<WorkInfo>> apkDownloadObserver = this::onApkDownloadWorkChanged;
  private boolean apkDownloadActive;
  private int apkDownloadVersionCode;
  private long apkDownloadedBytes, apkTotalBytes;
  // Identifies the job this updater started. WorkManager keeps the attempts of a unique work name
  // around after they end, so without this a cancelled or failed entry from an earlier try could
  // still move the banner while a newer download is running.
  @Nullable
  private String apkDownloadRunId;

  // Checking a downloaded APK means hashing ~50 MB and reading its signatures, so it never runs on
  // the main thread. A single thread serialises the checks, and a check that finishes after the
  // updater is gone is dropped.
  private final ExecutorService verificationExecutor = Executors.newSingleThreadExecutor(runnable -> new Thread(runnable, "AppUpdater-verify"));
  private volatile boolean destroyed;
  // Set while a tapped download waits for the background check, so repeated taps don't queue more.
  private boolean apkDownloadStartPending;

  @State
  private int state = State.NONE;

  public AppUpdater (BaseActivity context) {
    this.context = context;
    this.appContext = context.getApplicationContext();
    this.listeners = new ReferenceList<>();
    AppUpdateManager appUpdateManager = null;
    if (AppInstallationUtil.allowInAppGooglePlayUpdates(context)) {
      try {
        appUpdateManager = AppUpdateManagerFactory.create(context);
      } catch (Throwable t) {
        Log.e("Unable to initialize Google Play update manager", t);
      }
    }
    this.googlePlayUpdateManager = appUpdateManager;
    this.apkDownloadWork = WorkManager.getInstance(context.getApplicationContext())
      .getWorkInfosForUniqueWorkLiveData(TLUpdateDownloadWorker.UNIQUE_WORK_NAME);
    this.apkDownloadWork.observeForever(apkDownloadObserver);
  }

  @State
  public int state () {
    return state;
  }

  @FlowType
  public int flowType () {
    return flowType;
  }

  public long totalBytesToDownload () {
    return totalBytesToDownload;
  }

  @Nullable
  public String displayVersion () {
    return displayVersion;
  }

  @Nullable
  public String commit () {
    return commit;
  }

  public long bytesDownloaded () {
    return bytesDownloaded;
  }

  public void addListener (Listener listener) {
    listeners.add(listener);
  }

  public void removeListener (Listener listener) {
    listeners.remove(listener);
  }

  /** Stops observing the download job. The job keeps running on its own. */
  public void destroy () {
    destroyed = true;
    apkDownloadWork.removeObserver(apkDownloadObserver);
    verificationExecutor.shutdownNow();
  }

  /** Reports the result of {@link #verifyDownloadedApk} on the main thread. */
  private interface VerificationCallback {
    void onApkVerified (TLUpdateChecker.Info info, boolean valid);
  }

  /**
   * Checks {@code apk} against the manifest checksum and the installed app's signing certificate on
   * a background thread, then reports the outcome on the main thread.
   */
  private void verifyDownloadedApk (TLUpdateChecker.Info info, File apk, VerificationCallback callback) {
    verificationExecutor.execute(() -> {
      final boolean valid = TLUpdateDownloader.isDownloadedApkValid(appContext, apk, info);
      UI.post(() -> {
        if (!destroyed) {
          callback.onApkVerified(info, valid);
        }
      });
    });
  }

  public void checkForUpdates () {
    if (state == State.NONE) {
      if (!apkUrlFlowDisabled && apkUrlCheckFailures < MAX_APK_URL_CHECK_FAILURES) {
        checkForApkUrlUpdates();
      } else if (preferTelegramChannelFlow()) {
        checkForTelegramChannelUpdates();
      } else {
        checkForGooglePlayUpdates();
      }
    } else if (state == State.AVAILABLE) {
      offerUpdate();
    }
  }

  private void checkForApkUrlUpdates () {
    setState(State.CHECKING);
    TLUpdateChecker.fetch((info, error) -> UI.post(() -> {
      if (info == null) {
        // Temporarily unreachable: use a fallback source for now, but try the manifest again later.
        apkUrlCheckFailures++;
        onApkUrlFlowError();
        return;
      }
      if (!info.isNewerThan(TLUpdateChecker.installedVersionCode())) {
        // The installed app is up to date, so drop whatever an earlier update left behind.
        TLUpdateDownloader.cleanUp(context);
        apkUrlFlowDisabled = true;
        onApkUrlFlowError();
        return;
      }
      if (apkUpdateInfo == null || apkUpdateInfo.versionCode != info.versionCode) {
        bannerDismissed = false;
      }
      apkUpdateInfo = info;
      final File apk = TLUpdateDownloader.apkFile(context, info.versionCode);
      if (apkDownloadActive && apkDownloadVersionCode == info.versionCode) {
        // The download job kept running while the app was away: continue where it is instead of
        // offering the update again.
        onUpdateAvailable(FlowType.APK_URL, TLUpdateDownloader.downloadedSize(context, info), info.size, info.versionName, null, false);
        onUpdateDownloading();
        onUpdateDownloadProgress(apkDownloadedBytes, info.size > 0 ? info.size : apkTotalBytes);
        return;
      }
      if (!TLUpdateDownloader.looksDownloaded(apk, info)) {
        onUpdateAvailable(FlowType.APK_URL, TLUpdateDownloader.downloadedSize(context, info), info.size, info.versionName, null, false);
        return;
      }
      // A complete file is on disk, but it still has to pass the checksum and signature check. That
      // runs in the background, so the banner stays in CHECKING until the answer is in rather than
      // claiming the update is ready to install before it was verified.
      verifyDownloadedApk(info, apk, (verifiedInfo, valid) -> {
        if (flowType != FlowType.APK_URL || apkUpdateInfo == null || apkUpdateInfo.versionCode != verifiedInfo.versionCode || state != State.CHECKING) {
          return;
        }
        onUpdateAvailable(FlowType.APK_URL,
          valid ? apk.length() : TLUpdateDownloader.downloadedSize(context, verifiedInfo),
          valid ? apk.length() : verifiedInfo.size,
          verifiedInfo.versionName,
          null,
          valid
        );
      });
    }));
  }

  private void onApkUrlFlowError () {
    if (preferTelegramChannelFlow()) {
      checkForTelegramChannelUpdates();
    } else {
      checkForGooglePlayUpdates();
    }
  }

  /** Whether the offered update is marked critical in the manifest, meaning its banner cannot be dismissed. */
  public boolean isCritical () {
    return apkUpdateInfo != null && apkUpdateInfo.critical && flowType == FlowType.APK_URL;
  }

  public boolean isBannerDismissed () {
    return bannerDismissed;
  }

  public void dismissBanner () {
    if (!isCritical()) {
      bannerDismissed = true;
    }
  }

  public void cancelDownload () {
    if (flowType != FlowType.APK_URL) {
      return;
    }
    // The partial file is kept, so tapping download again resumes instead of starting over.
    // Forgetting the run id also drops the cancellation's own CANCELLED report, which would
    // otherwise arrive after the banner already went back to offering the download.
    apkDownloadRunId = null;
    TLUpdateDownloadWorker.cancel(context);
    apkDownloadActive = false;
    onUpdateDownloadCanceled();
  }

  private boolean preferTelegramChannelFlow () {
    // TODO: add server config to force
    if (googlePlayUpdateManager == null ||
      forceTelegramChannelFlow) return true;
    if (!googlePlayFlowError) return false;
    return AppInstallationUtil.isAppSideLoaded(AppContext.get());
  }

  public static AppInstallationUtil.PublicMarketUrls publicMarketUrls () {
    return new AppInstallationUtil.PublicMarketUrls(
      BuildConfig.DOWNLOAD_URL,
      BuildConfig.GOOGLE_PLAY_URL,
      BuildConfig.GALAXY_STORE_URL,
      BuildConfig.HUAWEI_APPGALLERY_URL,
      BuildConfig.AMAZON_APPSTORE_URL
    );
  }

  public static AppInstallationUtil.DownloadUrl getDownloadUrl (@Nullable String serverSuggestedDownloadUrl) {
    @AppInstallationUtil.InstallerId int installerId = AppInstallationUtil.getInstallerId(AppContext.get());
    AppInstallationUtil.PublicMarketUrls publicMarketUrls = publicMarketUrls();
    return publicMarketUrls.toDownloadUrl(installerId, serverSuggestedDownloadUrl);
  }

  private void setState (@State int state) {
    if (this.state != state) {
      final int oldState = this.state;
      this.state = state;
      for (Listener listener : listeners) {
        listener.onAppUpdateStateChanged(state, oldState, flowType == FlowType.TELEGRAM_CHANNEL || flowType == FlowType.APK_URL);
      }
    }
  }

  private void checkForGooglePlayUpdates () {
    if (googlePlayUpdateManager == null)
      return;
    setState(State.CHECKING);
    googlePlayUpdateManager.getAppUpdateInfo().addOnSuccessListener(updateInfo -> {
      this.googlePlayUpdateInfo = updateInfo;
      int installStatus = updateInfo.installStatus();
      if (installStatus == InstallStatus.DOWNLOADED) {
        onUpdateAvailable(FlowType.GOOGLE_PLAY, updateInfo.bytesDownloaded(), updateInfo.totalBytesToDownload(), "#" + (updateInfo.availableVersionCode() / 1000), null, true);
      } else if (installStatus == InstallStatus.FAILED) {
        onGooglePlayFlowError();
      } else {
        int updateAvailability = updateInfo.updateAvailability();
        switch (updateAvailability) {
          case UpdateAvailability.UPDATE_AVAILABLE: {
            onUpdateAvailable(FlowType.GOOGLE_PLAY, updateInfo.bytesDownloaded(), updateInfo.totalBytesToDownload(), "#" + (updateInfo.availableVersionCode() / 1000), null, false);
            break;
          }
          case UpdateAvailability.UNKNOWN: {
            onGooglePlayFlowError();
            break;
          }
          case UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS:
          case UpdateAvailability.UPDATE_NOT_AVAILABLE: {
            if (AppInstallationUtil.isAppSideLoaded(AppContext.get())) {
              onGooglePlayFlowError();
            } else {
              onUpdateUnavailable();
            }
            break;
          }
        }
      }
    }).addOnFailureListener(e -> {
      Log.i("Unable to check for app updates", e);
      onGooglePlayFlowError();
    });
  }

  private void onGooglePlayFlowError () {
    if (!this.googlePlayFlowError) {
      this.googlePlayFlowError = true;
      if (preferTelegramChannelFlow()) {
        checkForTelegramChannelUpdates();
      } else {
        onUpdateUnavailable();
      }
    }
  }

  private boolean offerGooglePlayUpdate () {
    int updateType;
    if (context.hasTdlib()) {
      Tdlib tdlib = context.currentTdlib();
      updateType = tdlib.context().inRecoveryMode() || !tdlib.context().hasActiveAccounts() ? AppUpdateType.IMMEDIATE : AppUpdateType.FLEXIBLE;
    } else {
      updateType = AppUpdateType.IMMEDIATE;
    }
    if (googlePlayUpdateInfo.isUpdateTypeAllowed(updateType)) {
      try {
        googlePlayUpdateManager.startUpdateFlowForResult(googlePlayUpdateInfo, updateType, context, Intents.ACTIVITY_RESULT_GOOGLE_PLAY_UPDATE);
        return true;
      } catch (IntentSender.SendIntentException e) {
        Log.e("Unable to offer an update", e);
      }
    }
    return false;
  }

  public void onGooglePlayFlowActivityResult (int resultCode, Intent data) {
    switch (resultCode) {
      case BaseActivity.RESULT_OK: {
        try {
          googlePlayUpdateManager.registerListener(this);
        } catch (Throwable t) {
          Log.e("Unable to register listener", t);
        }
        break;
      }
      case Activity.RESULT_CANCELED:
      case ActivityResult.RESULT_IN_APP_UPDATE_FAILED: {
        onGooglePlayFlowError();
        break;
      }
    }
  }

  @Override
  public void onStateUpdate (@NonNull InstallState state) {
    final int installStatus = state.installStatus();
    if (installStatus == InstallStatus.FAILED) {
      final int errorCode = state.installErrorCode();
      Log.i("Google Play update failed, code: %d", errorCode);
      if (errorCode == InstallErrorCode.ERROR_PLAY_STORE_NOT_FOUND ||
        errorCode == InstallErrorCode.ERROR_APP_NOT_OWNED) {
        forceTelegramChannelFlow = true;
      }
      onGooglePlayFlowError();
    } else if (installStatus == InstallStatus.DOWNLOADING) {
      onUpdateDownloading();
      onUpdateDownloadProgress(state.bytesDownloaded(), state.totalBytesToDownload());
    } else if (installStatus == InstallStatus.DOWNLOADED) {
      googlePlayUpdateManager.unregisterListener(this);
      onUpdateAvailable(FlowType.GOOGLE_PLAY, state.bytesDownloaded(), state.totalBytesToDownload(), displayVersion, commit, true);
    }
  }

  private void checkForTelegramChannelUpdates () {
    setState(State.CHECKING);
    Tdlib tdlib = context.hasTdlib() ? context.currentTdlib() : null;
    if (tdlib == null || tdlib.context().inRecoveryMode() || !tdlib.isAuthorized()) {
      onUpdateUnavailable();
      return;
    }
    if (BuildConfig.EXPERIMENTAL || (!AppInstallationUtil.allowInAppTelegramUpdates(AppContext.get()) && !tdlib.hasUrgentInAppUpdate())) {
      onUpdateUnavailable();
      return;
    }
    tdlib.findUpdateFile(updateFile -> {
      RunnableBool act = updateFileLoadedAndExists -> tdlib.ui().post(() -> {
        if (updateFile != null) {
          this.telegramChannelTdlib = tdlib;
          this.telegramChannelFile = updateFile;
          TdApi.File file = updateFile.document.document;
          tdlib.listeners().addFileListener(file.id, this);
          onUpdateAvailable(FlowType.TELEGRAM_CHANNEL,
            file.local.downloadedSize,
            file.expectedSize,
            updateFile.version,
            updateFile.commit,
            updateFileLoadedAndExists
          );
        } else {
          onUpdateUnavailable();
        }
      });
      if (updateFile != null) {
        tdlib.files().isFileLoadedAndExists(updateFile.document.document, act);
      } else {
        act.runWithBool(false);
      }
    });
  }

  private boolean offerTelegramChannelUpdate () {
    switch (Settings.instance().getAutoUpdateMode()) {
      case Settings.AUTO_UPDATE_MODE_PROMPT: {
        ViewController<?> c = context.navigation().getCurrentStackItem();
        if (c != null && c.isFocused()) {
          final long bytesToDownload = totalBytesToDownload() - bytesDownloaded();
          final String displayVersion = displayVersion();
          final String commit = commit();
          ViewController.Options.Builder b = new ViewController.Options.Builder()
            .info(Lang.getMarkdownString(c,
              !StringUtils.isEmpty(displayVersion) ? R.string.AppUpdateAvailableVersionPrompt : R.string.AppUpdateAvailablePrompt,
              (target, argStart, argEnd, argIndex, needFakeBold) -> argIndex != 1 ? Lang.boldCreator().onCreateSpan(target, argStart, argEnd, argIndex, needFakeBold) : null,
              Strings.buildSize(bytesToDownload), displayVersion
            ))
            .item(new ViewController.OptionItem(R.id.btn_update, Lang.getString(R.string.DownloadUpdate), ViewController.OptionColor.BLUE, R.drawable.baseline_system_update_24));
          final String changesUrl = commit != null && !BuildConfig.COMMIT.equals(commit) ? BuildConfig.REMOTE_URL + "/compare/" + BuildConfig.COMMIT + "..." + commit : null;
          if (changesUrl != null) {
            b.item(new ViewController.OptionItem(R.id.btn_sourceCode, Lang.getString(R.string.UpdateSourceChanges), ViewController.OptionColor.NORMAL, R.drawable.baseline_code_24));
          }
          b.cancelItem();
          c.showOptions(b.build(), (optionItemView, id) -> {
            if (id == R.id.btn_update) {
              downloadUpdate();
            } else if (id == R.id.btn_sourceCode) {
              UI.openUrl(changesUrl);
            }
            return true;
          });
          return true;
        }
        break;
      }
      case Settings.AUTO_UPDATE_MODE_ALWAYS: {
        downloadUpdate();
        break;
      }
      case Settings.AUTO_UPDATE_MODE_WIFI_ONLY: {
        if (telegramChannelTdlib.networkType() instanceof TdApi.NetworkTypeWiFi) {
          downloadUpdate();
        } else {
          telegramChannelTdlib.listeners().subscribeToConnectivityUpdates(this);
          return true;
        }
        break;
      }
      case Settings.AUTO_UPDATE_MODE_NEVER: {
        break;
      }
    }
    return false;
  }

  @Override
  public void onConnectionTypeChanged (TdApi.NetworkType type) {
    if (type instanceof TdApi.NetworkTypeWiFi) {
      telegramChannelTdlib.listeners().unsubscribeFromConnectivityUpdates(this);
      checkForUpdates();
    }
  }

  @Override
  public void onUpdateFile (TdApi.UpdateFile updateFile) {
    telegramChannelTdlib.ui().post(() -> {
      TdApi.File currentFile = telegramChannelFile.document.document;
      if (updateFile.file.id == currentFile.id) {
        Td.copyTo(updateFile.file, currentFile);
        if (TD.isFileLoadedAndExists(updateFile.file)) {
          onUpdateAvailable(FlowType.TELEGRAM_CHANNEL, updateFile.file.local.downloadedSize, updateFile.file.expectedSize, telegramChannelFile.version, telegramChannelFile.commit, true);
        } else if (TD.isFileLoading(updateFile.file)) {
          onUpdateDownloading();
          onUpdateDownloadProgress(updateFile.file.local.downloadedSize, updateFile.file.expectedSize);
        } else {
          onUpdateDownloadCanceled();
        }
      } else {
        telegramChannelTdlib.listeners().removeFileListener(updateFile.file.id, this);
      }
    });
  }

  private void onUpdateAvailable (@FlowType int flowType, long bytesDownloaded, long totalBytesToDownload, @Nullable String displayVersion, @Nullable String commit, boolean readyToInstall) {
    this.flowType = flowType;
    this.bytesDownloaded = bytesDownloaded;
    this.totalBytesToDownload = totalBytesToDownload;
    this.displayVersion = displayVersion;
    this.commit = commit;
    if (readyToInstall) {
      setState(State.READY_TO_INSTALL);
    } else {
      setState(State.AVAILABLE);
      offerUpdate();
    }
  }

  public void offerUpdate () {
    if (!updateOffered) {
      switch (flowType) {
        case FlowType.NONE:
          // Do nothing.
          break;
        case FlowType.GOOGLE_PLAY: {
          updateOffered = offerGooglePlayUpdate();
          break;
        }
        case FlowType.TELEGRAM_CHANNEL: {
          updateOffered = offerTelegramChannelUpdate();
          break;
        }
        case FlowType.APK_URL: {
          // The bottom banner offers the update on its own.
          break;
        }
      }
    }
  }

  public void downloadUpdate () {
    if (state != State.AVAILABLE) {
      return;
    }
    switch (flowType) {
      case FlowType.NONE:
        // Do nothing.
        break;
      case FlowType.GOOGLE_PLAY: {
        updateOffered = offerGooglePlayUpdate();
        break;
      }
      case FlowType.TELEGRAM_CHANNEL: {
        // TODO add tdlib reference & show progress
        telegramChannelTdlib.files().downloadFile(telegramChannelFile.document.document);
        break;
      }
      case FlowType.APK_URL: {
        final TLUpdateChecker.Info info = apkUpdateInfo;
        if (info == null) {
          break;
        }
        final File apk = TLUpdateDownloader.apkFile(context, info.versionCode);
        if (TLUpdateDownloader.looksDownloaded(apk, info)) {
          // A complete file only saves the download if it verifies, and that check is too expensive
          // for the main thread: start the download if it fails.
          if (!apkDownloadStartPending) {
            apkDownloadStartPending = true;
            verifyDownloadedApk(info, apk, (verifiedInfo, valid) -> {
              apkDownloadStartPending = false;
              if (flowType != FlowType.APK_URL || apkUpdateInfo == null || apkUpdateInfo.versionCode != verifiedInfo.versionCode) {
                return;
              }
              if (valid) {
                onUpdateAvailable(FlowType.APK_URL, apk.length(), apk.length(), verifiedInfo.versionName, null, true);
              } else if (state == State.AVAILABLE) {
                startApkDownload(verifiedInfo);
              }
            });
          }
          break;
        }
        startApkDownload(info);
        break;
      }
    }
  }

  private void startApkDownload (TLUpdateChecker.Info info) {
    onUpdateDownloading();
    onUpdateDownloadProgress(TLUpdateDownloader.downloadedSize(context, info), info.size);
    // WorkManager owns the download from here: its progress and outcome come back through
    // onApkDownloadWorkChanged, also after the app was killed and reopened.
    apkDownloadRunId = TLUpdateDownloadWorker.enqueue(context, info);
  }

  private void onUpdateDownloadProgress (long bytesDownloaded, long totalBytesToDownload) {
    this.bytesDownloaded = bytesDownloaded;
    this.totalBytesToDownload = totalBytesToDownload;
    for (Listener listener : listeners) {
      listener.onAppUpdateDownloadProgress(bytesDownloaded, totalBytesToDownload);
    }
  }

  private void onApkDownloadWorkChanged (@Nullable List<WorkInfo> workInfos) {
    if (workInfos == null || workInfos.isEmpty()) {
      return;
    }
    WorkInfo workInfo = selectApkDownloadWorkInfo(workInfos);
    if (workInfo == null) {
      return;
    }
    final int versionCode = TLUpdateDownloadWorker.versionCodeFromTags(workInfo.getTags());
    switch (workInfo.getState()) {
      case ENQUEUED:
      case BLOCKED:
      case RUNNING: {
        apkDownloadActive = true;
        apkDownloadVersionCode = versionCode;
        Data progress = workInfo.getProgress();
        apkDownloadedBytes = progress.getLong(TLUpdateDownloadWorker.KEY_DOWNLOADED_BYTES, 0L);
        apkTotalBytes = progress.getLong(TLUpdateDownloadWorker.KEY_TOTAL_BYTES, 0L);
        TLUpdateChecker.Info info = apkUpdateInfo;
        if (flowType == FlowType.APK_URL && info != null && info.versionCode == versionCode) {
          onUpdateDownloading();
          onUpdateDownloadProgress(apkDownloadedBytes, info.size > 0 ? info.size : apkTotalBytes);
        }
        break;
      }
      case SUCCEEDED: {
        onApkDownloadFinished(versionCode, false);
        break;
      }
      case FAILED: {
        onApkDownloadFinished(versionCode, true);
        break;
      }
      case CANCELLED: {
        onApkDownloadFinished(versionCode, false);
        break;
      }
    }
  }

  private static boolean isApkDownloadRunning (@NonNull WorkInfo.State workState) {
    return workState == WorkInfo.State.ENQUEUED || workState == WorkInfo.State.BLOCKED || workState == WorkInfo.State.RUNNING;
  }

  /**
   * Picks the one job whose state may change the banner.
   *
   * <p>While this updater owns a run, only that run counts: a {@code CANCELLED} or {@code FAILED}
   * entry left by an earlier attempt for the same update must not, for example, put the banner back
   * to "download available" in the middle of a fresh download. In a new process there is no run id
   * yet, so the job that is still going is adopted; entries that already ended are covered by
   * {@link #checkForApkUrlUpdates()}, which looks at the file that is actually on disk.
   */
  @Nullable
  private WorkInfo selectApkDownloadWorkInfo (@NonNull List<WorkInfo> workInfos) {
    final String runId = apkDownloadRunId;
    for (WorkInfo workInfo : workInfos) {
      final String workRunId = TLUpdateDownloadWorker.runIdFromTags(workInfo.getTags());
      if (workRunId == null) {
        continue;
      }
      if (runId != null) {
        if (runId.equals(workRunId)) {
          return workInfo;
        }
      } else if (isApkDownloadRunning(workInfo.getState())) {
        apkDownloadRunId = workRunId;
        return workInfo;
      }
    }
    return null;
  }

  private void onApkDownloadFinished (int versionCode, boolean failed) {
    apkDownloadRunId = null;
    apkDownloadActive = false;
    TLUpdateChecker.Info info = apkUpdateInfo;
    if (flowType != FlowType.APK_URL || info == null || info.versionCode != versionCode) {
      return;
    }
    File apk = TLUpdateDownloader.apkFile(context, versionCode);
    if (!failed) {
      // The worker checks the file before it reports success; repeating the check is cheap for the
      // banner's peace of mind, but it hashes the APK, so it stays off the main thread.
      verifyDownloadedApk(info, apk, (verifiedInfo, valid) -> {
        if (flowType != FlowType.APK_URL || apkUpdateInfo == null || apkUpdateInfo.versionCode != verifiedInfo.versionCode) {
          return;
        }
        if (valid) {
          onUpdateAvailable(FlowType.APK_URL, apk.length(), apk.length(), verifiedInfo.versionName, null, true);
        } else if (state == State.DOWNLOADING) {
          setState(State.AVAILABLE);
        }
      });
      return;
    }
    if (state == State.DOWNLOADING) {
      setState(State.AVAILABLE);
      UI.showToast(R.string.AppUpdateDownloadFailed, Toast.LENGTH_LONG);
    }
  }

  public void installUpdate () {
    if (state != State.READY_TO_INSTALL) {
      return;
    }
    switch (flowType) {
      case FlowType.NONE:
        // Do nothing.
        break;
      case FlowType.TELEGRAM_CHANNEL: {
        // TODO guide on how to allow installing APKs
        UI.openFile(new TdlibContext(context, telegramChannelTdlib), telegramChannelFile.document.fileName, new File(telegramChannelFile.document.document.local.path), telegramChannelFile.document.mimeType, 0);
        break;
      }
      case FlowType.GOOGLE_PLAY: {
        googlePlayUpdateManager.completeUpdate();
        setState(State.INSTALLING);
        break;
      }
      case FlowType.APK_URL: {
        final TLUpdateChecker.Info info = apkUpdateInfo;
        if (info == null) {
          break;
        }
        final File apk = TLUpdateDownloader.apkFile(context, info.versionCode);
        if (!apk.exists()) {
          onUpdateDownloadCanceled();
          break;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.getPackageManager().canRequestPackageInstalls()) {
          requestUnknownSourcesPermission();
          break;
        }
        // The system installer takes over from here. The banner stays visible, so cancelling the
        // confirmation screen leaves a way to try again.
        Intents.openFile(context, apk, "application/vnd.android.package-archive");
        break;
      }
    }
  }

  private void requestUnknownSourcesPermission () {
    UI.showToast(R.string.AppUpdateAllowUnknownSources, Toast.LENGTH_LONG);
    try {
      context.startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + context.getPackageName())));
    } catch (Throwable t) {
      Log.e("Unable to open the unknown app sources settings", t);
    }
  }

  private void onUpdateDownloading () {
    if (state != State.AVAILABLE)
      return;
    setState(State.DOWNLOADING);
  }

  private void onUpdateDownloadCanceled () {
    if (state != State.DOWNLOADING && state != State.READY_TO_INSTALL)
      return;
    setState(State.AVAILABLE);
  }

  private void onUpdateUnavailable () {
    setState(State.NONE);
  }
}
