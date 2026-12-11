#!/system/bin/sh
# OpalDesk Universal Compositor daemon bootstrap script (safe under both shell uid=2000 and root uid=0).
#
# Exit codes (contract with AdbBootstrap / caller diagnostics):
#   20 - Unsafe script path or failed to drop root (uid=0) to shell (uid=2000)
#   21 - Failed to stage/extract a valid assets/opaldesk.jar from helper APK
#   22 - Failed to replace /data/local/tmp/opaldesk-cdx/bin/opaldesk.jar
#   23 - Helper APK not installed and no valid existing /data/local/tmp/opaldesk-cdx/bin/opaldesk.jar
#   24 - Helper APK signing certificate rejected by daemon --verify-helper
#   25 - Staged JAR SHA-256 did not match OPALDESK_JAR_SHA256

EXIT_DROP_ROOT=20
EXIT_STAGE_JAR=21
EXIT_SWAP_JAR=22
EXIT_NO_JAR=23
EXIT_UNTRUSTED_APK=24
EXIT_JAR_HASH=25

HELPER_PKG="com.chendx.opaldesk"
DAEMON_CLASS="io.github.lengsukq.opaldesk.daemon.OpalDeskDaemon"
DAEMON_JAR="/data/local/tmp/opaldesk-cdx/bin/opaldesk.jar"
DAEMON_LOG="/data/local/tmp/opaldesk-cdx/logs/opaldesk.log"
DAEMON_PID_DIR="/data/local/tmp/opaldesk-cdx/run"
DAEMON_PID_FILE="$DAEMON_PID_DIR/daemon.pids"
# Coexistence guard: the upstream io.github.lengsukq.opaldesk build runs the SAME OpalDeskDaemon
# class as the SAME shell uid=2000, so matching the process by its class name would see and kill
# BOTH daemons. Only the CLASSPATH in /proc/<pid>/environ tells them apart, so alive and kill below
# are restricted to app_process daemons whose CLASSPATH is exactly this build's jar.
daemon_classpath="$DAEMON_JAR"

if [ "$(id -u 2>/dev/null)" = "0" ] && [ "${OPALDESK_PREP_ONLY:-0}" != "1" ]; then
    SCRIPT_REAL=$(realpath "$0" 2>/dev/null || echo "$0")
    case "$SCRIPT_REAL" in
        *\'*|"")
            echo "ERR_UNSAFE_SCRIPT_PATH: refusing unsafe script path under root" >&2
            exit "$EXIT_DROP_ROOT"
            ;;
    esac
    if [ ! -f "$SCRIPT_REAL" ] || [ -L "$SCRIPT_REAL" ]; then
        echo "ERR_INVALID_SCRIPT: script path must be a regular file" >&2
        exit "$EXIT_DROP_ROOT"
    fi
    if [ "${OPALDESK_ROOT_ENHANCE:-0}" = "1" ]; then
        settings put global force_resizable_activities 1 >/dev/null 2>&1 || true
        settings put global enable_non_resizable_multi_window 1 >/dev/null 2>&1 || true
    fi
    # Prepare/extract JAR & logs strictly as uid=2000 (shell), then launch app_process directly so
    # OpalDeskDaemon.dropRootFailClosed() drops uid=0->2000 while keeping supplementary groups 3003/3011/1004.
    PREP_CMD="OPALDESK_PREP_ONLY=1 OPALDESK_ROOT_ENHANCE='${OPALDESK_ROOT_ENHANCE:-0}' OPALDESK_JAR_SHA256='${OPALDESK_JAR_SHA256:-}' /system/bin/sh '$SCRIPT_REAL'"
    su 2000 -c "$PREP_CMD" 2>/dev/null \
        || su shell -c "$PREP_CMD" 2>/dev/null \
        || su 2000 /system/bin/sh -c "$PREP_CMD" \
        || {
            echo "ERR_DROP_ROOT: failed to switch from root to shell uid 2000 before touching /data/local/tmp" >&2
            exit "$EXIT_DROP_ROOT"
        }
    LOG_DST=/dev/null
    if [ -f "$DAEMON_LOG" ] && [ ! -L "$DAEMON_LOG" ]; then
        LOG_DST="$DAEMON_LOG"
    fi
    DAEMON_EXTRA_ARG=""
    if [ "${OPALDESK_ROOT_ENHANCE:-0}" = "1" ]; then
        DAEMON_EXTRA_ARG="--root-enhance"
    fi
    export CLASSPATH="$DAEMON_JAR"
    (setsid /system/bin/app_process /data/local/tmp "$DAEMON_CLASS" $DAEMON_EXTRA_ARG </dev/null >>"$LOG_DST" 2>&1 &)
    sleep 0.5
    if ! is_daemon_alive; then
        nohup app_process /data/local/tmp "$DAEMON_CLASS" $DAEMON_EXTRA_ARG >>"$LOG_DST" 2>&1 </dev/null &
    fi
    sleep 1
    if [ "$LOG_DST" != "/dev/null" ]; then
        cat "$LOG_DST"
    fi
    exit 0
fi

# Writes this build's daemon PIDs to $DAEMON_PID_FILE (one per line) and echoes them. Never lists
# the upstream daemon: its CLASSPATH is /data/local/tmp/opaldesk/bin/opaldesk.jar, not ours.
our_daemon_pids() {
    (umask 077; mkdir -m 700 "$DAEMON_PID_DIR" 2>/dev/null || test -d "$DAEMON_PID_DIR")
    if [ -L "$DAEMON_PID_DIR" ] || [ ! -d "$DAEMON_PID_DIR" ]; then return 0; fi
    OPAL_ENV_PIDS="$DAEMON_PID_DIR/.environ.pids"
    OPAL_CMD_PIDS="$DAEMON_PID_DIR/.cmdline.pids"
    grep -l -z -x "CLASSPATH=$daemon_classpath" /proc/[0-9]*/environ 2>/dev/null | sed 's#.*proc/##; s#/environ##' | sort > "$OPAL_ENV_PIDS"
    grep -l 'OpalDeskDaemon' /proc/[0-9]*/cmdline 2>/dev/null | sed 's#.*proc/##; s#/cmdline##' | sort > "$OPAL_CMD_PIDS"
    comm -12 "$OPAL_ENV_PIDS" "$OPAL_CMD_PIDS" > "$DAEMON_PID_FILE"
    rm -f "$OPAL_ENV_PIDS" "$OPAL_CMD_PIDS"
    cat "$DAEMON_PID_FILE" 2>/dev/null
}

is_daemon_alive() {
    our_daemon_pids >/dev/null 2>&1
    [ -f "$DAEMON_PID_FILE" ] && [ ! -L "$DAEMON_PID_FILE" ] && [ -s "$DAEMON_PID_FILE" ]
}

stop_existing_daemon() {
    # --stop reaches only this build's daemon: it connects to the per-applicationId ctl socket
    # (@com.chendx.opaldesk.daemon.ctl), never the upstream one.
    timeout 8 env CLASSPATH="$1" /system/bin/app_process /data/local/tmp "$DAEMON_CLASS" --stop >/dev/null 2>&1 || true
    if is_daemon_alive; then
        our_daemon_pids 2>/dev/null | xargs -r kill 2>/dev/null || true
        sleep 1
        our_daemon_pids 2>/dev/null | xargs -r kill -KILL 2>/dev/null || true
    fi
    rm -f "$DAEMON_PID_FILE"
}

is_pk_zip() {
    [ -f "$1" ] && [ ! -L "$1" ] && [ -s "$1" ] && [ "$(dd if="$1" bs=1 count=2 2>/dev/null)" = "PK" ]
}

(test ! -L /data/local/tmp/opaldesk-cdx && (mkdir -m 700 /data/local/tmp/opaldesk-cdx 2>/dev/null || test -d /data/local/tmp/opaldesk-cdx) && test -d /data/local/tmp/opaldesk-cdx && test -O /data/local/tmp/opaldesk-cdx && chmod 700 /data/local/tmp/opaldesk-cdx && test ! -L /data/local/tmp/opaldesk-cdx/bin && (mkdir -m 700 /data/local/tmp/opaldesk-cdx/bin 2>/dev/null || test -d /data/local/tmp/opaldesk-cdx/bin) && test -d /data/local/tmp/opaldesk-cdx/bin && test -O /data/local/tmp/opaldesk-cdx/bin && chmod 700 /data/local/tmp/opaldesk-cdx/bin && test ! -L /data/local/tmp/opaldesk-cdx/config && (mkdir -m 700 /data/local/tmp/opaldesk-cdx/config 2>/dev/null || test -d /data/local/tmp/opaldesk-cdx/config) && test -d /data/local/tmp/opaldesk-cdx/config && test -O /data/local/tmp/opaldesk-cdx/config && chmod 700 /data/local/tmp/opaldesk-cdx/config && test ! -L /data/local/tmp/opaldesk-cdx/logs && (mkdir -m 700 /data/local/tmp/opaldesk-cdx/logs 2>/dev/null || test -d /data/local/tmp/opaldesk-cdx/logs) && test -d /data/local/tmp/opaldesk-cdx/logs && test -O /data/local/tmp/opaldesk-cdx/logs && chmod 700 /data/local/tmp/opaldesk-cdx/logs && test ! -L /data/local/tmp/opaldesk-cdx/cache && (mkdir -m 700 /data/local/tmp/opaldesk-cdx/cache 2>/dev/null || test -d /data/local/tmp/opaldesk-cdx/cache) && test -d /data/local/tmp/opaldesk-cdx/cache && test -O /data/local/tmp/opaldesk-cdx/cache && chmod 700 /data/local/tmp/opaldesk-cdx/cache && test ! -L /data/local/tmp/opaldesk-cdx/backup && (mkdir -m 700 /data/local/tmp/opaldesk-cdx/backup 2>/dev/null || test -d /data/local/tmp/opaldesk-cdx/backup) && test -d /data/local/tmp/opaldesk-cdx/backup && test -O /data/local/tmp/opaldesk-cdx/backup && chmod 700 /data/local/tmp/opaldesk-cdx/backup) || { echo ERR_STORAGE_DIR >&2; exit 20; }

APK_PATHS=$(pm path "$HELPER_PKG" 2>/dev/null | sed -n 's/^package://p' | tr -d '\r')

if [ -n "$APK_PATHS" ]; then
    TMP_JAR=$(mktemp /data/local/tmp/opaldesk-cdx/cache/opaldesk.XXXXXX 2>/dev/null)
    if [ -z "$TMP_JAR" ] || [ -L "$TMP_JAR" ]; then
        rm -f "$TMP_JAR" 2>/dev/null
        echo "ERR_STAGE_JAR: failed to create exclusive temp file in /data/local/tmp" >&2
        exit "$EXIT_STAGE_JAR"
    fi

    for p in $APK_PATHS; do
        if [ -n "$p" ] && [ -f "$p" ] && [ ! -L "$p" ]; then
            unzip -p "$p" assets/opaldesk.jar > "$TMP_JAR" 2>/dev/null
            if is_pk_zip "$TMP_JAR"; then
                break
            fi
        fi
    done

    if ! is_pk_zip "$TMP_JAR"; then
        rm -f "$TMP_JAR" 2>/dev/null
        echo "ERR_STAGE_JAR: failed to extract valid assets/opaldesk.jar from $HELPER_PKG" >&2
        exit "$EXIT_STAGE_JAR"
    fi

    if [ -n "$OPALDESK_JAR_SHA256" ]; then
        ACTUAL_SHA=$(sha256sum "$TMP_JAR" 2>/dev/null | cut -d' ' -f1)
        if [ "$ACTUAL_SHA" != "$OPALDESK_JAR_SHA256" ]; then
            rm -f "$TMP_JAR" 2>/dev/null
            echo "ERR_JAR_HASH: expected $OPALDESK_JAR_SHA256, got $ACTUAL_SHA" >&2
            exit "$EXIT_JAR_HASH"
        fi
    fi

    chmod 644 "$TMP_JAR" || { rm -f "$TMP_JAR" 2>/dev/null; exit "$EXIT_STAGE_JAR"; }

    if ! timeout 6 env CLASSPATH="$TMP_JAR" app_process /data/local/tmp "$DAEMON_CLASS" --verify-helper >/dev/null 2>&1; then
        rm -f "$TMP_JAR" 2>/dev/null
        echo "ERR_UNTRUSTED_APK: extracted daemon rejected $HELPER_PKG signing certificate" >&2
        exit "$EXIT_UNTRUSTED_APK"
    fi

    stop_existing_daemon "$TMP_JAR"

    rm -f "$DAEMON_JAR" 2>/dev/null
    if ! mv -f "$TMP_JAR" "$DAEMON_JAR" \
        || [ -L "$DAEMON_JAR" ] \
        || [ ! -s "$DAEMON_JAR" ]; then
        rm -f "$TMP_JAR" 2>/dev/null
        echo "ERR_SWAP_JAR: failed to replace $DAEMON_JAR" >&2
        exit "$EXIT_SWAP_JAR"
    fi

    # Vendor-neutral AOSP permissions (zero OEM/MIUI hardcodes, zero SYSTEM_ALERT_WINDOW).
    appops set "$HELPER_PKG" POST_NOTIFICATION allow 2>/dev/null
    appops set "$HELPER_PKG" RUN_ANY_IN_BACKGROUND allow 2>/dev/null
    appops set "$HELPER_PKG" ACCESS_RESTRICTED_SETTINGS allow 2>/dev/null
    pm grant "$HELPER_PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null
    pm grant "$HELPER_PKG" android.permission.ACCESS_LOCAL_NETWORK 2>/dev/null
    dumpsys deviceidle whitelist "+$HELPER_PKG" >/dev/null 2>&1
else
    if [ ! -e /data/local/tmp/opaldesk-cdx/bin/opaldesk.jar ] && [ ! -L /data/local/tmp/opaldesk-cdx/bin/opaldesk.jar ] && [ -f /data/local/tmp/opaldesk.jar ] && [ ! -L /data/local/tmp/opaldesk.jar ] && [ -s /data/local/tmp/opaldesk.jar ]; then
      if [ "$(dd if=/data/local/tmp/opaldesk.jar bs=1 count=2 2>/dev/null)" = "PK" ]; then
        (umask 077; set -C; cat /data/local/tmp/opaldesk.jar > /data/local/tmp/opaldesk-cdx/bin/opaldesk.jar) 2>/dev/null && chmod 444 /data/local/tmp/opaldesk-cdx/bin/opaldesk.jar || exit 23
      fi
    fi
    if ! is_pk_zip "$DAEMON_JAR"; then
        echo "ERR_NO_JAR: $HELPER_PKG not installed and $DAEMON_JAR missing or invalid" >&2
        exit "$EXIT_NO_JAR"
    fi
    stop_existing_daemon "$DAEMON_JAR"
fi

OPAL_ROTATE_SRC=
if [ -f /data/local/tmp/opaldesk-cdx/logs/opaldesk.log ] && [ ! -L /data/local/tmp/opaldesk-cdx/logs/opaldesk.log ] && [ -s /data/local/tmp/opaldesk-cdx/logs/opaldesk.log ]; then
  OPAL_ROTATE_SRC=/data/local/tmp/opaldesk-cdx/logs/opaldesk.log
elif [ -f /data/local/tmp/opaldesk.log ] && [ ! -L /data/local/tmp/opaldesk.log ] && [ -s /data/local/tmp/opaldesk.log ]; then
  OPAL_ROTATE_SRC=/data/local/tmp/opaldesk.log
fi
if [ -n "$OPAL_ROTATE_SRC" ] && [ ! -L /data/local/tmp/opaldesk-cdx/logs/opaldesk.prev.log ] && ([ ! -e /data/local/tmp/opaldesk-cdx/logs/opaldesk.prev.log ] || [ -f /data/local/tmp/opaldesk-cdx/logs/opaldesk.prev.log ]); then
  OPAL_ROTATE_TMP=$(mktemp /data/local/tmp/opaldesk-cdx/logs/.prev.XXXXXX 2>/dev/null)
  if [ -n "$OPAL_ROTATE_TMP" ] && tail -c 262144 "$OPAL_ROTATE_SRC" > "$OPAL_ROTATE_TMP" 2>/dev/null && [ -s "$OPAL_ROTATE_TMP" ] && mv -f "$OPAL_ROTATE_TMP" /data/local/tmp/opaldesk-cdx/logs/opaldesk.prev.log; then
    rm -f "$OPAL_ROTATE_SRC" 2>/dev/null || true
  else
    [ -z "$OPAL_ROTATE_TMP" ] || rm -f "$OPAL_ROTATE_TMP" 2>/dev/null
    echo OPALDESK_LOG_ROTATION_RETAINED >&2
  fi
fi
if [ -f /data/local/tmp/opaldesk-cdx/bin/opaldesk.jar ] && [ ! -L /data/local/tmp/opaldesk-cdx/bin/opaldesk.jar ] && [ -s /data/local/tmp/opaldesk-cdx/bin/opaldesk.jar ]; then rm -f /data/local/tmp/opaldesk.jar 2>/dev/null || true; fi

LOG_DST=/dev/null
if [ ! -L "$DAEMON_LOG" ] && ([ -f "$DAEMON_LOG" ] || (umask 077; set -C; : > "$DAEMON_LOG") 2>/dev/null); then
    chown -h 2000:2000 "$DAEMON_LOG" 2>/dev/null
    LOG_DST="$DAEMON_LOG"
fi
chown -h 2000:2000 "$DAEMON_JAR" 2>/dev/null

if [ "${OPALDESK_PREP_ONLY:-0}" = "1" ]; then
    exit 0
fi

DAEMON_EXTRA_ARG=""
if [ "${OPALDESK_ROOT_ENHANCE:-0}" = "1" ]; then
    DAEMON_EXTRA_ARG="--root-enhance"
fi

export CLASSPATH="$DAEMON_JAR"
CUR_CTX=$(id -Z 2>/dev/null || echo "")
case "$CUR_CTX" in
    *:shell:*)
        (setsid /system/bin/app_process /data/local/tmp "$DAEMON_CLASS" $DAEMON_EXTRA_ARG </dev/null >>"$LOG_DST" 2>&1 &)
        sleep 0.5
        ;;
    *)
        (setsid runcon u:r:shell:s0 /system/bin/app_process /data/local/tmp "$DAEMON_CLASS" $DAEMON_EXTRA_ARG </dev/null >>"$LOG_DST" 2>&1 &)
        sleep 0.5
        if ! is_daemon_alive; then
            (setsid /system/bin/app_process /data/local/tmp "$DAEMON_CLASS" $DAEMON_EXTRA_ARG </dev/null >>"$LOG_DST" 2>&1 &)
            sleep 0.5
        fi
        ;;
esac
if ! is_daemon_alive; then
    nohup app_process /data/local/tmp "$DAEMON_CLASS" $DAEMON_EXTRA_ARG >>"$LOG_DST" 2>&1 </dev/null &
fi
sleep 1
if [ "$LOG_DST" != "/dev/null" ]; then
    cat "$LOG_DST"
fi
