package com.benbenyu.btquicklaunch;

import android.content.Context;
import android.content.res.AssetManager;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/**
 * Extracts voice models bundled inside APK assets/voice-models/ into app internal filesDir on
 * first launch so new devices work offline with zero network downloads.
 */
final class BundledVoiceAssets {
  static synchronized void ensureExtracted(Context c, String assetSubDir, File targetDir) {
    if (c == null || assetSubDir == null || targetDir == null) return;
    File marker = new File(targetDir, ".bundled_ready");
    if (marker.isFile()) return;
    try {
      AssetManager am = c.getAssets();
      String assetPath = "voice-models/" + assetSubDir;
      String[] entries = am.list(assetPath);
      if (entries == null || entries.length == 0) return;

      if (!targetDir.exists()) targetDir.mkdirs();
      for (String name : entries) {
        File out = new File(targetDir, name);
        if (out.isFile() && out.length() > 0) continue;
        try (InputStream in = am.open(assetPath + "/" + name);
            FileOutputStream fos = new FileOutputStream(out)) {
          byte[] buf = new byte[16384];
          int n;
          while ((n = in.read(buf)) != -1) fos.write(buf, 0, n);
        }
      }
      try (FileOutputStream fos = new FileOutputStream(marker)) {
        fos.write('1');
      }
      AppLog.write("BUNDLED_ASSET_EXTRACTED dir=" + assetSubDir + " files=" + entries.length, null);
    } catch (Throwable t) {
      AppLog.write("BUNDLED_ASSET_ERR dir=" + assetSubDir + " err=" + t.getMessage(), t);
    }
  }
}
