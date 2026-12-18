#!/system/bin/sh
PKG=com.benbenyu.btquicklaunch
APP_UID=$(stat -c %u "/data/data/$PKG" 2>/dev/null || dumpsys package "$PKG" | awk -F= '/userId=/{print $2; exit}' | tr -d ' \r')
if [ -z "$APP_UID" ]; then
  echo "Package not found: $PKG" >&2
  exit 1
fi
magisk --sqlite "REPLACE INTO policies (uid,policy,until,logging,notification) VALUES ($APP_UID,2,0,1,0);"
magisk --sqlite "SELECT uid,policy,until FROM policies WHERE uid=$APP_UID;"
