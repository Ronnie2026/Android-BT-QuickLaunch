package com.benbenyu.btquicklaunch;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.Socket;
import java.net.URL;

/**
 * Forces direct physical-network connections (Wi-Fi / Cellular) bypassing VPN tunnels and system
 * HTTP proxies for domestic voice assistant services (Volcengine Ark/ASR/TTS and LAN/ECS MCP).
 */
final class DirectNet {
  private static volatile Context appContext;

  static void init(Context context) {
    if (context != null) appContext = context.getApplicationContext();
  }

  private static Network findDirectNetwork() {
    Context c = appContext;
    if (c == null) return null;
    try {
      ConnectivityManager cm =
          (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
      if (cm == null) return null;
      Network wifiNet = null;
      Network otherNet = null;
      for (Network n : cm.getAllNetworks()) {
        NetworkCapabilities nc = cm.getNetworkCapabilities(n);
        if (nc == null) continue;
        if (nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue;
        if (!nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue;
        if (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
          wifiNet = n;
          break;
        }
        if (otherNet == null) otherNet = n;
      }
      return wifiNet != null ? wifiNet : otherNet;
    } catch (Throwable ignored) {
      return null;
    }
  }

  static HttpURLConnection openConnection(String urlStr) throws IOException {
    URL url = new URL(urlStr);
    Network direct = findDirectNetwork();
    if (direct != null) {
      try {
        return (HttpURLConnection) direct.openConnection(url, Proxy.NO_PROXY);
      } catch (Throwable ignored) {
      }
    }
    return (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
  }

  static Socket createDirectSocket() throws IOException {
    Network direct = findDirectNetwork();
    if (direct != null) {
      try {
        return direct.getSocketFactory().createSocket();
      } catch (Throwable ignored) {
      }
    }
    return new Socket(Proxy.NO_PROXY);
  }
}
