#!/system/bin/sh
# VisionStab: put every package that declares android.permission.CAMERA on
# the requested user (default 0) into the module scope using the Vector /
# Vector-TS CLI, enable the module, and set the auto_include row (include
# new apps) when sqlite3 is available.
# Run as root: su -c 'sh scripts/scope_all.sh' [user_id]
set -u
PATH=/system/bin:/system/xbin:/vendor/bin:/product/bin:/apex/com.android.runtime/bin:$PATH
export PATH
USER_ID="${1:-0}"
MODULE=com.visionstab.module
DB=/data/adb/lspd/config/modules_config.db

CLI=""
for c in /data/adb/lspd/cli /data/adb/lspd/bin/cli; do
    if [ -x "$c" ]; then
        CLI="$c"
        break
    fi
done
if [ -z "$CLI" ]; then
    echo "ERROR: no se encontró /data/adb/lspd/cli (CLI de Vector/LSPosed)." >&2
    echo "En LSPosed normal selecciona las apps de cámara en el gestor." >&2
    exit 2
fi

# Find sqlite3 in PATH, root manager dirs, or Termux (for auto_include).
SQLITE=""
if command -v sqlite3 >/dev/null 2>&1; then
    SQLITE="$(command -v sqlite3)"
fi
if [ -z "$SQLITE" ]; then
    for s in /data/adb/lspd/bin/sqlite3 /data/adb/ksu/bin/sqlite3 \
             /data/adb/magisk/sqlite3 /data/adb/ap/bin/sqlite3 \
             /data/data/com.termux/files/usr/bin/sqlite3; do
        if [ -x "$s" ]; then
            SQLITE="$s"
            break
        fi
    done
fi

# Best effort: make sure the module itself is enabled.
"$CLI" modules enable "$MODULE" >/dev/null 2>&1 || true

# Package list for the requested user.
PKGS="$(cmd package list packages --user "$USER_ID" 2>/dev/null | cut -d: -f2 | sort -u)"
if [ -z "$PKGS" ]; then
    PKGS="$(pm list packages --user "$USER_ID" 2>/dev/null | cut -d: -f2 | sort -u)"
fi
if [ -z "$PKGS" ]; then
    echo "ERROR: no se pudo obtener la lista de paquetes del usuario $USER_ID." >&2
    exit 1
fi

FOUND=0
BATCH=""
COUNT=0
add_batch() {
    [ -n "$BATCH" ] || return 0
    # shellcheck disable=SC2086
    OUT="$("$CLI" scope add "$MODULE" $BATCH 2>&1)"
    RC=$?
    if [ "$RC" -ne 0 ]; then
        echo "ERROR: falló '$CLI scope add' (código $RC)." >&2
        [ -n "$OUT" ] && echo "$OUT" >&2
        echo "Si el gestor rechaza el alcance por el scope estático del módulo," >&2
        echo "añade las apps de cámara desde el gestor de LSPosed/Vector." >&2
        return 1
    fi
    BATCH=""
    COUNT=0
    return 0
}

for p in $PKGS; do
    case "$p" in
        "$MODULE"|android) continue ;;
    esac
    if dumpsys package "$p" 2>/dev/null | grep -qE 'android\.permission\.CAMERA([^A-Za-z0-9_]|$)'; then
        FOUND=$((FOUND + 1))
        BATCH="$BATCH $p/$USER_ID"
        COUNT=$((COUNT + 1))
        if [ "$COUNT" -ge 80 ]; then
            add_batch || exit 3
        fi
    fi
done
add_batch || exit 3

if [ "$FOUND" -eq 0 ]; then
    echo "ERROR: no se encontraron paquetes con permiso CAMERA en el usuario $USER_ID." >&2
    exit 1
fi
echo "Paquetes de cámara añadidos al alcance: $FOUND"

if [ -n "$SQLITE" ] && [ -f "$DB" ]; then
    if "$SQLITE" "$DB" "INSERT OR IGNORE INTO auto_include(mid,user_id) SELECT mid,$USER_ID FROM modules WHERE module_pkg_name='$MODULE';" >/dev/null 2>&1; then
        echo "auto_include activado para el usuario $USER_ID."
    else
        echo "AVISO: no se pudo escribir auto_include (¿esquema distinto?)." >&2
    fi
else
    echo "AVISO: no se encontró sqlite3; se aplicó el alcance actual, pero las apps nuevas no se incluirán solas." >&2
    echo "Activa 'Incluir nuevas apps' en el gestor o instala sqlite3 (p. ej. en Termux)." >&2
fi

TOTAL="$("$CLI" scope ls "$MODULE" 2>/dev/null | tail -n +3 | wc -l | tr -d ' ')"
echo "Alcance actual del módulo: ${TOTAL:-?} entradas."
echo "Fuerza la detención y reabre las apps de cámara para aplicar los hooks."
