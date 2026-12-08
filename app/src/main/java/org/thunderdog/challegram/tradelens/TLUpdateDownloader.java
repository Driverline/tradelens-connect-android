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
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;
import android.os.SystemClock;

import androidx.annotation.Nullable;

import org.thunderdog.challegram.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Set;
import java.util.TreeSet;

/**
 * Downloads an update APK into the app's files directory, resuming a partially downloaded file with an
 * HTTP {@code Range} request, and only hands it over once it matches both the manifest checksum and the
 * signing certificate of the installed app.
 *
 * <p>The download itself is a synchronous call so it can run inside
 * {@link TLUpdateDownloadWorker} and keep going while the app is in the background.
 *
 * <p>The file lives in {@code files/updates/} so that {@code provider_paths.xml} can expose it to the
 * system installer through the app's {@code FileProvider}.
 */
public final class TLUpdateDownloader {
  private static final String UPDATES_DIR = "updates";

  /**
   * Only one update file is ever written at a time. The lock also covers a worker that WorkManager
   * stopped but that is still finishing its last block while a replacement worker starts.
   */
  private static final Object DOWNLOAD_LOCK = new Object();

  /** Called from the downloading thread, throttled to a few updates per second. */
  public interface ProgressCallback {
    void onProgress (long bytesDownloaded, long totalBytesToDownload);
  }

  /** Lets the job that owns the download ask it to stop between two blocks. */
  public interface CancelCheck {
    boolean isCancelled ();
  }

  private TLUpdateDownloader () { }

  public static File apkFile (Context context, int versionCode) {
    return new File(directory(context), "tradelens-connect-" + versionCode + ".apk");
  }

  private static File partialFile (Context context, int versionCode) {
    return new File(directory(context), "tradelens-connect-" + versionCode + ".apk.part");
  }

  private static File directory (Context context) {
    return new File(context.getFilesDir(), UPDATES_DIR);
  }

  /**
   * How much of this version is already on disk (a finished file counts as complete).
   *
   * <p>Only the file size is inspected, so this stays cheap enough for the main thread; whether the
   * finished file is actually valid is decided by {@link #isDownloadedApkValid}.
   */
  public static long downloadedSize (Context context, TLUpdateChecker.Info info) {
    File apk = apkFile(context, info.versionCode);
    if (looksDownloaded(apk, info)) {
      return apk.length();
    }
    File partial = partialFile(context, info.versionCode);
    return partial.exists() ? partial.length() : 0L;
  }

  /** Removes leftover update files, called once the installed app is at least as new as the manifest. */
  public static void cleanUp (Context context) {
    File dir = directory(context);
    File[] files = dir.listFiles();
    if (files == null) {
      return;
    }
    for (File file : files) {
      //noinspection ResultOfMethodCallIgnored
      file.delete();
    }
  }

  /**
   * Cheap check that {@code apk} might be complete, based on its presence and size only.
   *
   * <p>It exists so callers on the main thread can skip the expensive part of
   * {@link #isDownloadedApkValid}, which hashes the whole APK and reads its signatures.
   */
  public static boolean looksDownloaded (File apk, TLUpdateChecker.Info info) {
    if (!apk.exists() || apk.length() == 0) {
      return false;
    }
    return info.size <= 0 || apk.length() == info.size;
  }

  /** True when {@code apk} is complete, matches the manifest checksum and is signed by the same key as the running app. */
  public static boolean isDownloadedApkValid (Context context, File apk, TLUpdateChecker.Info info) {
    return looksDownloaded(apk, info) && sha256Matches(apk, info.sha256) && isSignedByInstalledApp(context, apk);
  }

  /**
   * Downloads {@code info} on the calling thread, resuming a partial file left by an earlier attempt.
   *
   * @return {@code null} when a verified APK is ready in {@link #apkFile}, otherwise one of
   *   {@code "cancelled"}, {@code "network"}, {@code "checksum"}, {@code "signature"} or {@code "storage"}.
   */
  public static @Nullable String download (Context context, TLUpdateChecker.Info info, ProgressCallback callback, CancelCheck cancelCheck) {
    synchronized (DOWNLOAD_LOCK) {
      final File target = apkFile(context, info.versionCode);
      final File partial = partialFile(context, info.versionCode);
      try {
        if (isDownloadedApkValid(context, target, info)) {
          return null;
        }
        File dir = directory(context);
        if (!dir.exists() && !dir.mkdirs()) {
          return "storage";
        }
        downloadTo(partial, info, callback, cancelCheck);
        if (cancelCheck.isCancelled()) {
          // Keep the partial file, so the next attempt continues from here.
          return "cancelled";
        }
        if (!sha256Matches(partial, info.sha256)) {
          // Never install something the manifest did not describe.
          //noinspection ResultOfMethodCallIgnored
          partial.delete();
          return "checksum";
        }
        if (!isSignedByInstalledApp(context, partial)) {
          //noinspection ResultOfMethodCallIgnored
          partial.delete();
          return "signature";
        }
        if (target.exists() && !target.delete()) {
          return "storage";
        }
        if (!partial.renameTo(target)) {
          return "storage";
        }
        return null;
      } catch (Throwable t) {
        Log.e("TradeLens update download failed", t);
        return "network";
      }
    }
  }

  private static void downloadTo (File partial, TLUpdateChecker.Info info, ProgressCallback callback, CancelCheck cancelCheck) throws IOException {
    boolean restarted = false;
    while (true) {
      long existing = partial.exists() ? partial.length() : 0L;
      if (info.size > 0 && existing > info.size) {
        //noinspection ResultOfMethodCallIgnored
        partial.delete();
        existing = 0L;
      }
      HttpURLConnection connection = (HttpURLConnection) new URL(info.apkUrl).openConnection();
      try {
        connection.setConnectTimeout(15000);
        connection.setReadTimeout(30000);
        connection.setRequestProperty("Accept-Encoding", "identity");
        if (existing > 0) {
          connection.setRequestProperty("Range", "bytes=" + existing + "-");
        }
        int code = connection.getResponseCode();
        if (code == 416 && !restarted) {
          // The partial file does not belong to this build any more: start over once.
          restarted = true;
          //noinspection ResultOfMethodCallIgnored
          partial.delete();
          continue;
        }
        boolean append = code == HttpURLConnection.HTTP_PARTIAL;
        if (code != HttpURLConnection.HTTP_OK && !append) {
          throw new IOException("http " + code);
        }
        int contentLength = connection.getContentLength();
        long total = info.size > 0 ? info.size : (append ? existing + contentLength : contentLength);
        long done = append ? existing : 0L;
        try (InputStream in = connection.getInputStream(); FileOutputStream out = new FileOutputStream(partial, append)) {
          byte[] buffer = new byte[64 * 1024];
          long lastReport = 0L;
          int n;
          while ((n = in.read(buffer)) != -1) {
            out.write(buffer, 0, n);
            done += n;
            if (cancelCheck.isCancelled()) {
              return;
            }
            long now = SystemClock.elapsedRealtime();
            if (now - lastReport >= 200L) {
              lastReport = now;
              callback.onProgress(done, total);
            }
          }
          out.flush();
        }
        callback.onProgress(done, total);
        return;
      } finally {
        connection.disconnect();
      }
    }
  }

  public static boolean sha256Matches (File file, @Nullable String expected) {
    if (expected == null || expected.length() != 64) {
      return false;
    }
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      try (InputStream in = new FileInputStream(file)) {
        byte[] buffer = new byte[64 * 1024];
        int n;
        while ((n = in.read(buffer)) != -1) {
          digest.update(buffer, 0, n);
        }
      }
      return expected.equalsIgnoreCase(hex(digest.digest()));
    } catch (Throwable t) {
      return false;
    }
  }

  /**
   * Flags for reading signer certificates.
   *
   * <p>{@code getPackageArchiveInfo()} only collects certificates when the deprecated
   * {@link PackageManager#GET_SIGNATURES} flag is part of the request: asking for
   * {@link PackageManager#GET_SIGNING_CERTIFICATES} alone leaves {@code PackageInfo.signingInfo}
   * and {@code PackageInfo.signatures} null (AOSP issues 159537841 and 243324820), which makes every
   * downloaded APK look unsigned. Both flags are requested instead.
   */
  private static int signatureFlags () {
    return Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
      ? PackageManager.GET_SIGNING_CERTIFICATES | PackageManager.GET_SIGNATURES
      : PackageManager.GET_SIGNATURES;
  }

  /**
   * Compares the signer certificates of the downloaded APK with the ones of the running app, so a
   * checksum that was computed from a tampered file cannot be used to install a foreign build.
   */
  public static boolean isSignedByInstalledApp (Context context, File apk) {
    try {
      PackageManager pm = context.getPackageManager();
      String packageName = context.getPackageName();
      final int flags = signatureFlags();
      PackageInfo archived = pm.getPackageArchiveInfo(apk.getPath(), flags);
      PackageInfo installed = pm.getPackageInfo(packageName, flags);
      if (!isSamePackage(archived, packageName) || installed == null) {
        return false;
      }
      Set<String> archivedHashes = signerHashes(archived);
      return !archivedHashes.isEmpty() && archivedHashes.equals(signerHashes(installed));
    } catch (Throwable t) {
      Log.e("Unable to compare app signatures", t);
      return false;
    }
  }

  private static boolean isSamePackage (@Nullable PackageInfo archived, String packageName) {
    return archived != null && packageName.equals(archived.packageName);
  }

  /**
   * The certificates the platform collected for a package, preferring {@code signingInfo} and
   * falling back to the deprecated {@code signatures} that some versions only fill in.
   */
  private static Set<String> signerHashes (PackageInfo info) {
    Set<String> hashes = new TreeSet<>();
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && info.signingInfo != null) {
      addHashes(hashes, info.signingInfo.getApkContentsSigners());
    }
    if (hashes.isEmpty()) {
      addHashes(hashes, info.signatures);
    }
    return hashes;
  }

  private static void addHashes (Set<String> hashes, Signature[] signatures) {
    if (signatures == null) {
      return;
    }
    for (Signature signature : signatures) {
      hashes.add(hex(signature.toByteArray()));
    }
  }

  private static String hex (byte[] data) {
    StringBuilder builder = new StringBuilder(data.length * 2);
    for (byte b : data) {
      int value = b & 0xff;
      if (value < 0x10) {
        builder.append('0');
      }
      builder.append(Integer.toHexString(value));
    }
    return builder.toString();
  }
}
