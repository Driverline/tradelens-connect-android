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

import android.os.Build;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;
import org.thunderdog.challegram.BuildConfig;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;

/**
 * Reads the hosted update manifest for TradeLens Connect.
 *
 * <p>The manifest is a plain, unauthenticated JSON file, so it can be served by any static host:
 *
 * <pre>
 * {
 *   "versionCode": 1833,
 *   "versionName": "0.30.0.1833",
 *   "url": "https://example.com/releases/tradelens-connect-1833.apk",
 *   "sha256": "64 lowercase hex characters of the APK file",
 *   "size": 47210368,
 *   "changelog": "Optional text shown when an update is offered",
 *   "critical": false,
 *   "variants": [
 *     { "flavor": "Latest", "minSdk": 33, "url": "…", "sha256": "…", "size": 55172631 },
 *     { "flavor": "Qrs", "minSdk": 29, "url": "…", "sha256": "…", "size": 56739101 }
 *   ]
 * }
 * </pre>
 *
 * <p>When {@code variants} is present, the entry whose {@code minSdk} is the highest the running
 * device satisfies is used, so an Android 10–12 device is not handed a build that only runs on
 * Android 13+. The top-level {@code url}, {@code sha256} and {@code size} are the fallback for
 * manifests without variants, or when no variant applies to this device.
 *
 * <p>{@code versionCode} is the base version code from {@code version.properties}
 * ({@code version.app}), not the per-ABI code that ends up in the published APK: the per-ABI code is
 * {@code base * 1000 + sdk * 100 + abi}, so a manifest must never contain those values.
 *
 * <p>{@code url} must use HTTPS and {@code sha256} is mandatory: a manifest that does not carry a
 * checksum is rejected, rather than trusting whatever the same host happens to serve.
 */
public final class TLUpdateChecker {
  /** Where the manifest lives. Publish the file here before shipping a build that points at it. */
  public static final String MANIFEST_URL = "https://tradelens360ai.live/app/version.json";

  private TLUpdateChecker () { }

  public static final class Info {
    public final int versionCode;
    public final String versionName;
    public final String apkUrl;
    public final String sha256;
    public final long size;
    public final String changelog;
    public final boolean critical;

    Info (int versionCode, String versionName, String apkUrl, String sha256, long size, String changelog, boolean critical) {
      this.versionCode = versionCode;
      this.versionName = versionName;
      this.apkUrl = apkUrl;
      this.sha256 = sha256;
      this.size = size;
      this.changelog = changelog;
      this.critical = critical;
    }

    public boolean isNewerThan (int installedVersionCode) {
      return versionCode > installedVersionCode;
    }
  }

  /** Called on a background thread. Exactly one of {@code info} and {@code error} is non-null. */
  public interface Callback {
    void onResult (@Nullable Info info, @Nullable String error);
  }

  /** The base version code of the running app, i.e. what the manifest's {@code versionCode} is compared with. */
  public static int installedVersionCode () {
    return BuildConfig.ORIGINAL_VERSION_CODE;
  }

  public static void fetch (Callback callback) {
    new Thread(() -> {
      HttpURLConnection connection = null;
      Info info = null;
      String error = null;
      try {
        connection = (HttpURLConnection) new URL(MANIFEST_URL).openConnection();
        connection.setRequestMethod("GET");
        connection.setConnectTimeout(15000);
        connection.setReadTimeout(20000);
        connection.setRequestProperty("Cache-Control", "no-cache");
        int code = connection.getResponseCode();
        if (code != 200) {
          error = "http " + code;
        } else {
          info = parse(new JSONObject(readAll(connection.getInputStream())));
          if (info == null) {
            error = "invalid";
          }
        }
      } catch (Throwable t) {
        error = "network";
      } finally {
        if (connection != null) {
          connection.disconnect();
        }
      }
      callback.onResult(info, error);
    }, "tradelens-update-check").start();
  }

  /** The download an update should use: either the chosen variant or the manifest's top-level entry. */
  private static final class Source {
    final String apkUrl;
    final String sha256;
    final long size;

    Source (String apkUrl, String sha256, long size) {
      this.apkUrl = apkUrl;
      this.sha256 = sha256;
      this.size = size;
    }
  }

  private static @Nullable Info parse (JSONObject json) {
    int versionCode = json.optInt("versionCode", 0);
    if (versionCode <= 0) {
      return null;
    }
    Source source = pickSource(json);
    if (source == null) {
      return null;
    }
    return new Info(
      versionCode,
      json.optString("versionName", ""),
      source.apkUrl,
      source.sha256,
      source.size,
      json.optString("changelog", ""),
      json.optBoolean("critical", false)
    );
  }

  /**
   * The variant with the highest {@code minSdk} that this device satisfies, falling back to the
   * top-level entry when the manifest has no usable variant for it.
   */
  private static @Nullable Source pickSource (JSONObject json) {
    JSONArray variants = json.optJSONArray("variants");
    Source best = null;
    int bestMinSdk = -1;
    if (variants != null) {
      for (int i = 0; i < variants.length(); i++) {
        JSONObject variant = variants.optJSONObject(i);
        if (variant == null) {
          continue;
        }
        int minSdk = variant.optInt("minSdk", 0);
        if (minSdk > Build.VERSION.SDK_INT || minSdk < bestMinSdk) {
          continue;
        }
        Source source = readSource(variant);
        if (source == null) {
          continue;
        }
        best = source;
        bestMinSdk = minSdk;
      }
    }
    return best != null ? best : readSource(json);
  }

  private static @Nullable Source readSource (JSONObject json) {
    String apkUrl = json.optString("url", "").trim();
    String sha256 = json.optString("sha256", "").trim().toLowerCase(Locale.US);
    if (!apkUrl.startsWith("https://") || sha256.length() != 64) {
      return null;
    }
    return new Source(apkUrl, sha256, Math.max(0L, json.optLong("size", 0L)));
  }

  private static String readAll (InputStream in) throws java.io.IOException {
    try (InputStream stream = in) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buffer = new byte[4096];
      int n;
      while ((n = stream.read(buffer)) > 0) {
        out.write(buffer, 0, n);
      }
      return out.toString("UTF-8");
    }
  }
}
