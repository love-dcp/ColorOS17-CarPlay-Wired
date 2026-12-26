#!/system/bin/sh
# Session supervisor used by CarPlayService (com.n.ocarhost).
# It starts start_carplay_wired.sh, exposes a small state file to the app,
# and restores USB/phone display when the user stops or the daemon exits.

CARPLAY_DIR=/data/local/tmp/carplay
STATE_FILE=$CARPLAY_DIR/apk_session.state
LOG_FILE=$CARPLAY_DIR/apk_session.log
STOP_FILE=$CARPLAY_DIR/apk_stop_request
PID_FILE=$CARPLAY_DIR/apk_session.pid

mkdir -p "$CARPLAY_DIR" 2>/dev/null
chmod 777 "$CARPLAY_DIR" 2>/dev/null

log() {
    echo "[$(date '+%Y-%m-%d %H:%M:%S')] [apk] $*" >> "$LOG_FILE"
}

set_state() {
    echo "$1" > "$STATE_FILE"
    chmod 644 "$STATE_FILE" 2>/dev/null
}

cleanup() {
    trap '' TERM INT HUP
    set_state stopping
    log "cleanup start"
    if [ -n "${SPID:-}" ]; then
        kill -TERM "$SPID" 2>/dev/null
    fi
    sleep 1
    pkill -TERM -f com.n.ocarhost.OcarCastHost 2>/dev/null
    pkill -TERM -f com.n.ocarhost.AudioCaptureHost 2>/dev/null
    am force-stop com.oplus.ocar 2>/dev/null
    pkill -TERM -f carplay_usb_daemon 2>/dev/null
    if [ -f "$CARPLAY_DIR/restore_oppo_usb.sh" ]; then
        sh "$CARPLAY_DIR/restore_oppo_usb.sh" >> "$LOG_FILE" 2>&1
    fi
    sleep 1
    sh "$CARPLAY_DIR/restore_phone_resolution.sh" 2>/dev/null
    sleep 1
    sh "$CARPLAY_DIR/restore_phone_resolution.sh" 2>/dev/null
    rm -f "$STOP_FILE" "$CARPLAY_DIR/daemon.pid" "$PID_FILE"
    set_state idle
    log "cleanup done"
}

trap 'cleanup; exit 0' TERM INT HUP

rm -f "$STOP_FILE"
echo $$ > "$PID_FILE"
chmod 644 "$PID_FILE" 2>/dev/null
set_state starting
log "session starting (pid=$$)"

# Clear stale pieces from a previous session.
pkill -TERM -f start_carplay_wired.sh 2>/dev/null
pkill -KILL -f carplay_usb_daemon 2>/dev/null
sleep 0.3

sh "$CARPLAY_DIR/start_carplay_wired.sh" --timeout 86400 > "$CARPLAY_DIR/start.log" 2>&1 &
SPID=$!
log "start_carplay_wired pid=$SPID"

RUNNING_SEEN=0
while :; do
    if [ -f "$STOP_FILE" ]; then
        log "stop requested"
        break
    fi
    if ! kill -0 "$SPID" 2>/dev/null; then
        log "start_carplay_wired exited"
        break
    fi
    DPID=$(cat "$CARPLAY_DIR/daemon.pid" 2>/dev/null | tr -d '\r\n')
    if [ -n "$DPID" ]; then
        if kill -0 "$DPID" 2>/dev/null && [ -f "$CARPLAY_DIR/daemon_ready" ]; then
            if [ "$(cat "$STATE_FILE" 2>/dev/null)" != "running" ]; then
                set_state running
                log "daemon ready, pid=$DPID"
            fi
            RUNNING_SEEN=1
        elif [ "$RUNNING_SEEN" = "1" ]; then
            log "daemon $DPID exited; stopping session"
            break
        fi
    fi
    sleep 1
done

cleanup
exit 0
