#!/system/bin/sh
# VisionStab: put every package that declares android.permission.CAMERA on
# user 0 into the module scope. Vector-TS framework (the one with the
# /data/adb/lspd/cli helper); run as root.
set -eu
MODULE=com.visionstab.module
CLI=/data/adb/lspd/cli
DB=/data/adb/lspd/config/modules_config.db
[ -x "$CLI" ] || { echo "missing $CLI (Vector-TS CLI); on stock LSPosed use the manager to select camera apps" >&2; exit 2; }
set --
for p in $(pm list packages | cut -d: -f2); do
    if dumpsys package "$p" 2>/dev/null | grep -q 'android.permission.CAMERA'; then
        set -- "$@" "$p/0"
    fi
done
[ "$#" -gt 0 ] || { echo "no packages with CAMERA permission found" >&2; exit 1; }
"$CLI" scope add "$MODULE" "$@"
if command -v sqlite3 >/dev/null 2>&1; then
    sqlite3 "$DB" "INSERT OR IGNORE INTO auto_include(mid,user_id) SELECT mid,0 FROM modules WHERE module_pkg_name='$MODULE';"
fi
"$CLI" scope ls "$MODULE" | tail -n +3 | wc -l
