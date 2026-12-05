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
package org.thunderdog.challegram.ui;

import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;

import org.drinkless.tdlib.TdApi;
import org.thunderdog.challegram.R;
import org.thunderdog.challegram.core.Lang;
import org.thunderdog.challegram.navigation.DoubleHeaderView;
import org.thunderdog.challegram.telegram.Tdlib;
import org.thunderdog.challegram.tool.UI;
import org.thunderdog.challegram.tradelens.TLConsent;

/**
 * The TradeLens screen: hosts the TradeLens Connect mini app inside the client.
 *
 * Telegram signs the launch data (initData) through TDLib's openWebApp, exactly as official Telegram does,
 * so the TradeLens server can verify the user's Telegram identity. This client does not run Telegram Mini Apps
 * in general; it only opens this one, from the TradeLens bot, and only allows navigation within the TradeLens site.
 */
public class TradeLensController extends WebkitController<Void> {
  private static final String BOT_USERNAME = "TradeLensagentBot";
  private static final String SITE_HOST = "tradelens360ai.live";
  private static final String MINIAPP_URL = "https://" + SITE_HOST + "/tg/";

  private long launchId;
  private boolean opened;
  private boolean consentAsked;
  private DoubleHeaderView header;
  /** The signal to show first (from an alert's button), or null for the normal dashboard. */
  private String signalId;

  /** True only for the TradeLens Mini App's own address (https, the TradeLens site, under /tg/). */
  public static boolean isMiniAppUrl (String url) {
    if (url == null) {
      return false;
    }
    try {
      Uri uri = Uri.parse(url);
      return "https".equals(uri.getScheme()) && SITE_HOST.equals(uri.getHost()) && uri.getUserInfo() == null
        && uri.getPath() != null && uri.getPath().startsWith("/tg/");
    } catch (Throwable t) {
      return false;
    }
  }

  /**
   * Opens the Mini App from an alert's button (address like .../tg/?s=<signal id>). Ignored unless it is the Mini App's own address.
   * Telegram is always asked to open the plain Mini App address; the signal id is added to the page address afterwards,
   * so the launch does not depend on Telegram accepting a custom address.
   */
  public void setLaunchUrl (String url) {
    if (isMiniAppUrl(url)) {
      try {
        String id = Uri.parse(url).getQueryParameter("s");
        signalId = id != null && id.matches("\\d{1,18}") ? id : null;
      } catch (Throwable t) {
        signalId = null;
      }
    }
  }

  private static String withSignal (String url, String id) {
    int hash = url.indexOf('#');
    String base = hash >= 0 ? url.substring(0, hash) : url;
    String fragment = hash >= 0 ? url.substring(hash) : "";
    return base + (base.contains("?") ? "&s=" : "?s=") + id + fragment;
  }

  public TradeLensController (Context context, Tdlib tdlib) {
    super(context, tdlib);
  }

  @Override
  protected void onCreateWebView (DoubleHeaderView headerCell, WebView webView) {
    header = headerCell;
    headerCell.setTitle(R.string.TradeLens);
    webView.getSettings().setAllowFileAccess(false);
    webView.getSettings().setAllowContentAccess(false);
    // The base class allows mixed content and third-party cookies for its general web view screens; this screen only
    // loads the TradeLens site, so nothing on it needs either.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
      webView.getSettings().setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
      CookieManager.getInstance().setAcceptThirdPartyCookies(webView, false);
    }
    webView.addJavascriptInterface(new Bridge(webView), "TelegramWebviewProxy");
    if (TLConsent.accepted()) {
      openMiniApp();
    } else {
      status("Waiting for your approval");
    }
  }

  /** The first-use notice is shown once the screen is in front, so it cannot be lost while the screen is still opening. */
  @Override
  public void onFocus () {
    super.onFocus();
    if (!consentAsked && !opened && !TLConsent.accepted()) {
      consentAsked = true;
      TLConsent.ask(this, this::openMiniApp, this::declined);
    }
  }

  /** Nothing on this screen loads without the notice being accepted, so declining returns where the user came from. */
  private void declined () {
    if (!isDestroyed()) {
      navigateBack();
    }
  }

  /** Shows what the screen is doing under its title, so a stall can be told apart from a slow load. */
  private void status (String text) {
    UI.post(() -> {
      if (!isDestroyed() && header != null) {
        header.setSubtitle(text);
      }
    });
  }

  @Override
  protected void onPageProgress (float progress) {
    super.onPageProgress(progress);
    if (progress >= 1f) {
      status("");
    }
  }

  private void openMiniApp () {
    if (opened) {
      return;
    }
    opened = true;
    status("Finding the TradeLens bot");
    tdlib.send(new TdApi.SearchPublicChat(BOT_USERNAME), (chat, error) -> {
      if (chat == null || chat.type.getConstructor() != TdApi.ChatTypePrivate.CONSTRUCTOR) {
        failed(error);
        return;
      }
      long botUserId = ((TdApi.ChatTypePrivate) chat.type).userId;
      status("Asking Telegram to open TradeLens");
      TdApi.WebAppOpenParameters parameters = new TdApi.WebAppOpenParameters(null, "TradeLensConnect", new TdApi.WebAppOpenModeFullSize());
      tdlib.send(new TdApi.OpenWebApp(chat.id, botUserId, MINIAPP_URL, null, null, parameters), (info, openError) -> {
        if (info == null || info.url == null || info.url.url == null) {
          failed(openError);
          return;
        }
        launchId = info.launchId;
        status("Loading TradeLens");
        final String url = signalId != null ? withSignal(info.url.url, signalId) : info.url.url;
        UI.post(() -> {
          if (!isDestroyed()) {
            loadUrl(url);
          }
        });
      });
    });
  }

  private void failed (TdApi.Error error) {
    opened = false;
    final String reason = error != null ? " (" + error.code + ": " + error.message + ")" : "";
    status("Could not open" + reason);
    UI.post(() -> {
      if (!isDestroyed()) {
        UI.showToast(Lang.getString(R.string.TradeLensUnavailable) + reason, android.widget.Toast.LENGTH_LONG);
      }
    });
  }

  @Override
  public void destroy () {
    super.destroy();
    if (launchId != 0) {
      tdlib.send(new TdApi.CloseWebApp(launchId), tdlib.typedOkHandler());
      launchId = 0;
    }
  }

  @Override
  protected boolean hasSpecialProcessing () {
    return true;
  }

  /** Returns true when the navigation is handled here (blocked in the web view). Only the TradeLens site stays inside the app. */
  @Override
  protected boolean processSpecial (Uri url) {
    if (url == null) {
      return true;
    }
    if ("https".equals(url.getScheme()) && SITE_HOST.equals(url.getHost())) {
      return false;
    }
    if ("about".equals(url.getScheme())) {
      return false;
    }
    if ("https".equals(url.getScheme())) {
      UI.openUrl(url.toString());
    }
    return true;
  }

  /** The minimum of Telegram's web view bridge that the TradeLens mini app needs. */
  private final class Bridge {
    private final WebView view;

    Bridge (WebView view) {
      this.view = view;
    }

    @JavascriptInterface
    public void postEvent (String eventType, String eventData) {
      if (!"web_app_close".equals(eventType)) {
        return;
      }
      // WebView calls this on its JS thread; read the page address on the UI thread. Any frame or
      // redirect on the page can reach the bridge, so only the mini app itself may close the screen.
      UI.post(() -> {
        if (!isDestroyed() && isMiniAppUrl(view.getUrl())) {
          navigateBack();
        }
      });
    }
  }
}
