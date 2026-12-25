#!/system/bin/sh
# start_carplay_wired.sh
# Root launcher for Milestone 1 wired CarPlay USB daemon.
#
# - Saves the original OPPO USB gadget state once.
# - Reconfigures /config/usb_gadget/g1 as Apple iPhone 0x05AC:0x12A8 with
#   FunctionFS iAP2 interface on /dev/usb-ffs/iap2.
# - Starts carplay_usb_daemon and binds the UDC.
# - Safety watchdog: --timeout <seconds> (default 120). On timeout or
#   INT/TERM/EXIT it runs restore_oppo_usb.sh so wired ADB revives.
# - HUP and PIPE are ignored so an ADB disconnect caused by UDC rebind does
#   not abort the script before the watchdog fires.
#
# Usage:
#   sh start_carplay_wired.sh [--timeout <seconds>]
#                             [--trigger-role-switch-after-ms <N>]
#   nohup sh start_carplay_wired.sh --timeout 600 >/dev/null 2>&1 &

set -u

GADGET=/config/usb_gadget/g1
CONFIG_DIR="$GADGET/configs/b.1"
UDC_NAME="a600000.dwc3"
FFS_IAP2_MOUNT=/dev/usb-ffs/iap2
CARPLAY_DIR=/data/local/tmp/carplay
DAEMON="$CARPLAY_DIR/carplay_usb_daemon"
STATE_FILE="$CARPLAY_DIR/usb_state.env"
START_LOG="$CARPLAY_DIR/start.log"
READY_MARKER="$CARPLAY_DIR/daemon_ready"
ROLE_MARKER="$CARPLAY_DIR/role_switched"
DAEMON_PID_FILE="$CARPLAY_DIR/daemon.pid"

ROLE_NODE_1=/sys/class/usb_role/a600000.ssusb-role-switch/role
ROLE_NODE_2=/sys/devices/platform/soc/a600000.ssusb/mode
ROLE_NODE_3=/sys/class/typec/port0/data_role

TIMEOUT=300
USB_PROFILE=iphone
DAEMON_EXTRA_ARGS=""
POS_TIMEOUT_SET=0
POS_ENGINE_SET=0
POS_PROFILE_SET=0
ENGINE_SET=0

SCRIPT_DIR="$(cd "$(dirname "$0")" 2>/dev/null && pwd)"
if [ -x "$SCRIPT_DIR/restore_oppo_usb.sh" ]; then
    RESTORE_SCRIPT="$SCRIPT_DIR/restore_oppo_usb.sh"
elif [ -x "$CARPLAY_DIR/restore_oppo_usb.sh" ]; then
    RESTORE_SCRIPT="$CARPLAY_DIR/restore_oppo_usb.sh"
else
    RESTORE_SCRIPT=""
fi

while [ $# -gt 0 ]; do
    case "$1" in
        --timeout)
            if [ $# -lt 2 ]; then
                echo "missing value for --timeout" >&2
                exit 2
            fi
            TIMEOUT="$2"
            shift 2
            ;;
        --timeout=*)
            TIMEOUT="${1#*=}"
            shift
            ;;
        --trigger-role-switch-after-ms)
            if [ $# -lt 2 ]; then
                echo "missing value for --trigger-role-switch-after-ms" >&2
                exit 2
            fi
            DAEMON_EXTRA_ARGS="$DAEMON_EXTRA_ARGS --trigger-role-switch-after-ms $2"
            shift 2
            ;;
        --trigger-role-switch-after-ms=*)
            val="${1#*=}"
            DAEMON_EXTRA_ARGS="$DAEMON_EXTRA_ARGS --trigger-role-switch-after-ms $val"
            shift
            ;;
        --engine)
            if [ $# -lt 2 ]; then
                echo "missing value for --engine" >&2
                exit 2
            fi
            case "$2" in
                auto|rust|builtin) ;;
                *)
                    echo "invalid --engine value: $2" >&2
                    exit 2
                    ;;
            esac
            DAEMON_EXTRA_ARGS="$DAEMON_EXTRA_ARGS --engine $2"
            ENGINE_SET=1
            shift 2
            ;;
        --engine=*)
            val="${1#*=}"
            case "$val" in
                auto|rust|builtin) ;;
                *)
                    echo "invalid --engine value: $val" >&2
                    exit 2
                    ;;
            esac
            DAEMON_EXTRA_ARGS="$DAEMON_EXTRA_ARGS --engine $val"
            ENGINE_SET=1
            shift
            ;;
        --usb-profile)
            if [ $# -lt 2 ]; then
                echo "missing value for --usb-profile" >&2
                exit 2
            fi
            case "$2" in
                iap2|iphone|carplay)
                    USB_PROFILE="$2"
                    POS_PROFILE_SET=1
                    ;;
                *)
                    echo "invalid --usb-profile value: $2 (expected iap2|iphone|carplay)" >&2
                    exit 2
                    ;;
            esac
            shift 2
            ;;
        --usb-profile=*)
            val="${1#*=}"
            case "$val" in
                iap2|iphone|carplay)
                    USB_PROFILE="$val"
                    POS_PROFILE_SET=1
                    ;;
                *)
                    echo "invalid --usb-profile value: $val (expected iap2|iphone|carplay)" >&2
                    exit 2
                    ;;
            esac
            shift
            ;;
        -h|--help)
            echo "Usage: $0 [timeout] [engine] [usb-profile] [--timeout <seconds>] [--trigger-role-switch-after-ms <N>] [--engine <auto|rust|builtin>] [--usb-profile <iap2|iphone|carplay>]"
            exit 0
            ;;
        *)
            if [ "$POS_TIMEOUT_SET" = "0" ]; then
                case "$1" in
                    ''|*[!0-9]*)
                        echo "unknown argument: $1" >&2
                        exit 2
                        ;;
                esac
                TIMEOUT="$1"
                POS_TIMEOUT_SET=1
                shift
            elif [ "$POS_ENGINE_SET" = "0" ]; then
                case "$1" in
                    auto|rust|builtin)
                        DAEMON_EXTRA_ARGS="$DAEMON_EXTRA_ARGS --engine $1"
                        POS_ENGINE_SET=1
                        ENGINE_SET=1
                        ;;
                    iap2|iphone|carplay)
                        if [ "$POS_PROFILE_SET" = "1" ]; then
                            echo "unknown argument: $1" >&2
                            exit 2
                        fi
                        USB_PROFILE="$1"
                        POS_PROFILE_SET=1
                        ;;
                    *)
                        echo "invalid --engine value: $1" >&2
                        exit 2
                        ;;
                esac
                shift
            elif [ "$POS_PROFILE_SET" = "0" ]; then
                case "$1" in
                    iap2|iphone|carplay)
                        USB_PROFILE="$1"
                        POS_PROFILE_SET=1
                        ;;
                    *)
                        echo "invalid --usb-profile value: $1 (expected iap2|iphone|carplay)" >&2
                        exit 2
                        ;;
                esac
                shift
            else
                echo "unknown argument: $1" >&2
                exit 2
            fi
            ;;
    esac
done

# Default engine: the built-in active-SYN link initiator.  The Toyota Allion
# head unit never sends its own iAP2 SYN after DETECT, so the passive Rust
# engine deadlocks; only an explicit --engine rust selects legacy behaviour.
if [ "$ENGINE_SET" = "0" ]; then
    DAEMON_EXTRA_ARGS="$DAEMON_EXTRA_ARGS --engine builtin"
fi

DAEMON_EXTRA_ARGS="$DAEMON_EXTRA_ARGS --usb-profile $USB_PROFILE"
# Optional extra daemon args (diagnostics): CARPLAY_EXTRA_ARGS="--test-carplay-reenum"
if [ -n "${CARPLAY_EXTRA_ARGS:-}" ]; then
    DAEMON_EXTRA_ARGS="$DAEMON_EXTRA_ARGS $CARPLAY_EXTRA_ARGS"
fi

case "$TIMEOUT" in
    ''|*[!0-9]*)
        echo "invalid --timeout value: $TIMEOUT" >&2
        exit 2
        ;;
esac
if [ "$TIMEOUT" -lt 1 ]; then
    echo "--timeout must be >= 1" >&2
    exit 2
fi

mkdir -p "$CARPLAY_DIR" 2>/dev/null || true
log() {
    msg="[$(date '+%Y-%m-%d %H:%M:%S')] [start] $*"
    echo "$msg" >> "$START_LOG" 2>/dev/null || true
    echo "$msg"
}

if [ "$(id -u)" != "0" ]; then
    echo "ERROR: must run as root" >&2
    exit 1
fi

if [ -z "$RESTORE_SCRIPT" ]; then
    # Last-resort location used when scripts are pushed into CARPLAY_DIR.
    if [ -f "$CARPLAY_DIR/restore_oppo_usb.sh" ]; then
        RESTORE_SCRIPT="$CARPLAY_DIR/restore_oppo_usb.sh"
        chmod 755 "$RESTORE_SCRIPT" 2>/dev/null || true
    fi
fi
if [ -z "$RESTORE_SCRIPT" ] || [ ! -f "$RESTORE_SCRIPT" ]; then
    echo "ERROR: restore_oppo_usb.sh not found next to $0 or in $CARPLAY_DIR" >&2
    exit 1
fi
chmod 755 "$RESTORE_SCRIPT" 2>/dev/null || true

if [ ! -x "$DAEMON" ]; then
    echo "ERROR: daemon not executable: $DAEMON" >&2
    exit 1
fi

if [ ! -d "$GADGET" ]; then
    echo "ERROR: configfs gadget not found: $GADGET" >&2
    exit 1
fi

# ---------------------------------------------------------------------------
# Save original OPPO USB state once (never overwrite after first save).
# ---------------------------------------------------------------------------
if [ ! -f "$STATE_FILE" ]; then
    OV=$(cat "$GADGET/idVendor" 2>/dev/null | tr -d ' \r\n')
    OP=$(cat "$GADGET/idProduct" 2>/dev/null | tr -d ' \r\n')
    OUDC=$(cat "$GADGET/UDC" 2>/dev/null | tr -d ' \r\n')
    # Guard against capturing AOA/Apple IDs from a previous half-applied run.
    case "$OV" in
        0x18d1|0x18D1|0x05ac|0x05AC)
            OV="0x22d9"
            OP="0x2769"
            ;;
    esac
    case "$OP" in
        0x18d1|0x18D1|0x05ac|0x05AC)
            OV="0x22d9"
            OP="0x2769"
            ;;
    esac
    [ -n "$OV" ] || OV="0x22d9"
    [ -n "$OP" ] || OP="0x2769"
    [ -n "$OUDC" ] || OUDC="$UDC_NAME"
    ORIG_USB_CONFIG=$(getprop sys.usb.config 2>/dev/null | tr -d '\r\n')
    case "$ORIG_USB_CONFIG" in
        ''|none|*accessory*|adb)
            # adb-only wins no Windows adb enumeration; keep composite mtp,adb
            ORIG_USB_CONFIG="mtp,adb"
            ;;
    esac

    # Capture original OPPO USB descriptor fields, sanitizing any values
    # polluted by a previous Apple/CarPlay run back to OPPO PKJ110 defaults.
    O_BCDDEVICE=$(cat "$GADGET/bcdDevice" 2>/dev/null | tr -d ' \r\n"')
    O_BCDUSB=$(cat "$GADGET/bcdUSB" 2>/dev/null | tr -d ' \r\n"')
    O_MAX_SPEED=$(cat "$GADGET/max_speed" 2>/dev/null | tr -d ' \r\n"')
    O_MANUFACTURER=$(cat "$GADGET/strings/0x409/manufacturer" 2>/dev/null | tr -d '\r\n"')
    O_PRODUCT=$(cat "$GADGET/strings/0x409/product" 2>/dev/null | tr -d '\r\n"')
    O_SERIAL=$(cat "$GADGET/strings/0x409/serialnumber" 2>/dev/null | tr -d ' \r\n"')
    O_CONFIG_STR=$(cat "$CONFIG_DIR/strings/0x409/configuration" 2>/dev/null | tr -d '\r\n"')
    O_MAXPOWER=$(cat "$CONFIG_DIR/MaxPower" 2>/dev/null | tr -d ' \r\n"')
    O_BMATTRIBUTES=$(cat "$CONFIG_DIR/bmAttributes" 2>/dev/null | tr -d ' \r\n"')
    O_OS_DESC_USE=$(cat "$GADGET/os_desc/use" 2>/dev/null | tr -d ' \r\n"')

    case "$O_BCDDEVICE" in
        ''|0x1208|0X1208|*[Aa]pple*) O_BCDDEVICE="0x0606" ;;
    esac
    case "$O_BCDUSB" in
        ''|0x0200|0X0200|*[Aa]pple*) O_BCDUSB="0x0210" ;;
    esac
    case "$O_MAX_SPEED" in
        ''|high-speed) O_MAX_SPEED="super-speed-plus" ;;
    esac
    case "$O_MANUFACTURER" in
        ''|*[Aa]pple*) O_MANUFACTURER="OPPO" ;;
    esac
    case "$O_PRODUCT" in
        ''|*[Ii][Pp]hone*|*[Aa]pple*|*PTP*|*iAP*) O_PRODUCT="OPPO Find X8 Ultra" ;;
    esac
    case "$O_SERIAL" in
        ''|00008110001a2b3c4d5e6f7a|00008110001A2B3C4D5E6F7A|0123456789ABCDEF) O_SERIAL="95c2d261" ;;
    esac
    case "$O_CONFIG_STR" in
        ''|*[Cc]ar[Pp]lay*|*[Aa]pple*|[Ii][Pp]hone*|*iAP*|*PTP*) O_CONFIG_STR="adb" ;;
    esac
    case "$O_MAXPOWER" in
        ''|500) O_MAXPOWER="900" ;;
    esac
    case "$O_BMATTRIBUTES" in
        ''|0xC0|0xc0) O_BMATTRIBUTES="0x80" ;;
    esac
    case "$O_OS_DESC_USE" in
        ''|0) O_OS_DESC_USE="1" ;;
    esac
    [ -n "$O_BCDDEVICE" ] || O_BCDDEVICE="0x0606"
    [ -n "$O_BCDUSB" ] || O_BCDUSB="0x0210"
    [ -n "$O_MAX_SPEED" ] || O_MAX_SPEED="super-speed-plus"
    [ -n "$O_MANUFACTURER" ] || O_MANUFACTURER="OPPO"
    [ -n "$O_PRODUCT" ] || O_PRODUCT="OPPO Find X8 Ultra"
    [ -n "$O_SERIAL" ] || O_SERIAL="95c2d261"
    [ -n "$O_CONFIG_STR" ] || O_CONFIG_STR="adb"
    [ -n "$O_MAXPOWER" ] || O_MAXPOWER="900"
    [ -n "$O_BMATTRIBUTES" ] || O_BMATTRIBUTES="0x80"
    [ -n "$O_OS_DESC_USE" ] || O_OS_DESC_USE="1"

    LINKS=""
    BAD_LINK=0
    for l in "$CONFIG_DIR"/f*; do
        if [ -L "$l" ]; then
            tgt=$(readlink "$l" 2>/dev/null)
            case "$tgt" in
                *accessory.gs2*) BAD_LINK=1 ;;
            esac
            LINKS="$LINKS $(basename "$l")=$tgt"
        fi
    done
    if [ "$BAD_LINK" = "1" ] || [ -z "$LINKS" ]; then
        LINKS=" f1=../../../../usb_gadget/g1/functions/ffs.adb"
    fi
    {
        echo "ORIG_IDVENDOR='$OV'"
        echo "ORIG_IDPRODUCT='$OP'"
        echo "ORIG_UDC='$OUDC'"
        echo "ORIG_USB_CONFIG='$ORIG_USB_CONFIG'"
        echo "ORIG_LINKS='$LINKS'"
        echo "ORIG_BCDDEVICE='$O_BCDDEVICE'"
        echo "ORIG_BCDUSB='$O_BCDUSB'"
        echo "ORIG_MAX_SPEED='$O_MAX_SPEED'"
        echo "ORIG_MANUFACTURER='$O_MANUFACTURER'"
        echo "ORIG_PRODUCT='$O_PRODUCT'"
        echo "ORIG_SERIAL='$O_SERIAL'"
        echo "ORIG_CONFIG_STR='$O_CONFIG_STR'"
        echo "ORIG_MAXPOWER='$O_MAXPOWER'"
        echo "ORIG_BMATTRIBUTES='$O_BMATTRIBUTES'"
        echo "ORIG_OS_DESC_USE='$O_OS_DESC_USE'"
    } > "$STATE_FILE"
    chmod 600 "$STATE_FILE" 2>/dev/null || true
    log "saved original USB state: VID=$OV PID=$OP UDC=$OUDC usb_config=$ORIG_USB_CONFIG links=[$LINKS] bcdDevice=$O_BCDDEVICE bcdUSB=$O_BCDUSB max_speed=$O_MAX_SPEED manufacturer=$O_MANUFACTURER product=$O_PRODUCT serial=$O_SERIAL config_str=$O_CONFIG_STR MaxPower=$O_MAXPOWER bmAttributes=$O_BMATTRIBUTES os_desc_use=$O_OS_DESC_USE"
else
    log "using saved original USB state: $STATE_FILE"
fi

# ---------------------------------------------------------------------------
# Safety trap / watchdog
# ---------------------------------------------------------------------------
RESTORED=0
DPID=""

restore_now() {
    reason="$1"
    if [ "$RESTORED" = "1" ]; then
        return 0
    fi
    RESTORED=1
    log "RESTORE TRIGGERED: $reason"
    trap - EXIT INT TERM
    if [ -n "${DPID:-}" ]; then
        kill "$DPID" 2>/dev/null || true
    fi
    if [ -x "$RESTORE_SCRIPT" ]; then
        "$RESTORE_SCRIPT" || sh "$RESTORE_SCRIPT" || true
    else
        sh "$RESTORE_SCRIPT" || true
    fi
    log "RESTORE FINISHED: $reason"
    return 0
}

on_exit() {
    rc=$?
    if [ "$RESTORED" != "1" ]; then
        restore_now "exit code $rc"
    fi
    exit "$rc"
}

trap on_exit EXIT
trap 'restore_now "signal INT"; exit 130' INT
trap 'restore_now "signal TERM"; exit 143' TERM
trap '' HUP
trap '' PIPE

# ---------------------------------------------------------------------------
# Configure gadget in peripheral mode with Apple iPhone IDs + ffs.iap2
# ---------------------------------------------------------------------------
log "=== CarPlay wired start: timeout=${TIMEOUT}s extra=[${DAEMON_EXTRA_ARGS}] ==="

# Detach existing gadget first via Android init.
setprop sys.usb.config none 2>/dev/null || true
i=0
while [ "$i" -lt 20 ]; do
    OUDC_NOW=$(cat "$GADGET/UDC" 2>/dev/null | tr -d ' \r\n')
    [ -z "$OUDC_NOW" ] && break
    usleep 100000 2>/dev/null || sleep 0.1 2>/dev/null || sleep 1
    i=$((i + 1))
done
OUDC_NOW=$(cat "$GADGET/UDC" 2>/dev/null | tr -d ' \r\n')
if [ -n "$OUDC_NOW" ]; then
    UDC_ERR=$(echo "none" > "$GADGET/UDC" 2>&1)
    if [ $? -ne 0 ]; then
        log "WARN: failed to write none to UDC: ${UDC_ERR:-unknown error}"
    fi
fi
rm -f "$GADGET/os_desc/b.1" 2>/dev/null || true
for l in "$CONFIG_DIR"/f*; do
    if [ -L "$l" ] || [ -e "$l" ]; then
        rm -f "$l" 2>/dev/null || true
    fi
done
sleep 0.2

# Clean composite CarPlay configs/functions from a previous session.
for c in b.2 b.3 b.4 b.5 b.6; do
    if [ -d "$GADGET/configs/$c" ]; then
        for l in "$GADGET/configs/$c"/f*; do
            rm -f "$l" 2>/dev/null || true
        done
        rmdir "$GADGET/configs/$c" 2>/dev/null || true
    fi
done
rmdir "$GADGET/functions/ncm.cp0" 2>/dev/null || true
rmdir "$GADGET/functions/ncm.cp1" 2>/dev/null || true
rmdir "$GADGET/functions/ncm.c5a" 2>/dev/null || true
rmdir "$GADGET/functions/ncm.c5b" 2>/dev/null || true
umount /data/local/tmp/carplay/ffs_ptp 2>/dev/null || true
umount /data/local/tmp/carplay/ffs_pm 2>/dev/null || true
umount /data/local/tmp/carplay/ffs_d2 2>/dev/null || true
umount /data/local/tmp/carplay/ffs_d0 2>/dev/null || true
rmdir "$GADGET/functions/ffs.ptp" 2>/dev/null || true
rmdir "$GADGET/functions/ffs.pm" 2>/dev/null || true
rmdir "$GADGET/functions/ffs.d2" 2>/dev/null || true
rmdir "$GADGET/functions/ffs.d0" 2>/dev/null || true
for i in 0 1 2 3 4; do rmdir "$GADGET/functions/mass_storage.d$i" 2>/dev/null || true; done

# Ensure controller starts in peripheral/device mode.
[ -e "$ROLE_NODE_1" ] && echo "device" > "$ROLE_NODE_1" 2>/dev/null || true
[ -e "$ROLE_NODE_2" ] && echo "peripheral" > "$ROLE_NODE_2" 2>/dev/null || true
[ -e "$ROLE_NODE_3" ] && echo "device" > "$ROLE_NODE_3" 2>/dev/null || true

# Kill any stale daemon from a previous run.
pkill -KILL -f carplay_usb_daemon 2>/dev/null || true

# Prepare ffs.iap2 function and clean old function links.
mkdir -p "$GADGET/functions/ffs.iap2" 2>/dev/null || {
    log "ERROR: cannot create functions/ffs.iap2"
    exit 1
}
mkdir -p "$CONFIG_DIR" 2>/dev/null || true
for l in "$CONFIG_DIR"/f*; do
    if [ -L "$l" ] || [ -e "$l" ]; then
        rm -f "$l" 2>/dev/null || true
    fi
done

# Remount /dev/usb-ffs/iap2.
mkdir -p "$FFS_IAP2_MOUNT" 2>/dev/null || true
if grep -q " $FFS_IAP2_MOUNT " /proc/mounts 2>/dev/null; then
    umount "$FFS_IAP2_MOUNT" 2>/dev/null || umount -l "$FFS_IAP2_MOUNT" 2>/dev/null || true
fi
if ! mount -t functionfs iap2 "$FFS_IAP2_MOUNT" 2>/dev/null; then
    log "ERROR: mount functionfs iap2 failed"
    exit 1
fi
log "mounted functionfs iap2 at $FFS_IAP2_MOUNT"

# Start daemon; it writes descriptors/strings then touches daemon_ready.
rm -f "$READY_MARKER" "$ROLE_MARKER"
# shellcheck disable=SC2086
"$DAEMON" $DAEMON_EXTRA_ARGS > /dev/null 2>&1 &
DPID=$!
echo "$DPID" > "$DAEMON_PID_FILE"
log "daemon started pid=$DPID"

# Wait up to 5 seconds for FunctionFS descriptors to be written.
i=0
while [ "$i" -lt 50 ]; do
    if [ -f "$READY_MARKER" ]; then
        break
    fi
    if ! kill -0 "$DPID" 2>/dev/null; then
        break
    fi
    usleep 100000 2>/dev/null || sleep 0.1 2>/dev/null || sleep 1
    i=$((i + 1))
done
if [ ! -f "$READY_MARKER" ]; then
    log "ERROR: daemon did not become ready (descriptors not written)"
    restore_now "daemon init failure"
    exit 1
fi
log "daemon ready: FunctionFS descriptors written"

# ---------------------------------------------------------------------------
# Configure full Apple iPhone 0x05AC:0x12A8 descriptors on /config/usb_gadget/g1
# (after UDC detach, BEFORE binding UDC).
# ---------------------------------------------------------------------------
write_desc() {
    node="$1"
    value="$2"
    if echo "$value" > "$node" 2>/dev/null; then
        return 0
    else
        log "WARN: failed to write '$value' to $node"
        return 1
    fi
}

if echo "0x05AC" > "$GADGET/idVendor" 2>/dev/null && \
   echo "0x12A8" > "$GADGET/idProduct" 2>/dev/null; then
    log "gadget ID set to 0x05AC:0x12A8 (Apple iPhone)"
else
    log "WARN: failed to write Apple idVendor/idProduct"
fi
write_desc "$GADGET/bcdUSB" "0x0200" || true
write_desc "$GADGET/bcdDevice" "0x1208" || true
write_desc "$GADGET/bDeviceClass" "0x00" || true
write_desc "$GADGET/bDeviceSubClass" "0x00" || true
write_desc "$GADGET/bDeviceProtocol" "0x00" || true
# max_speed may be read-only/unsupported on some kernels.
if echo "high-speed" > "$GADGET/max_speed" 2>/dev/null; then
    log "gadget max_speed=high-speed"
else
    log "gadget max_speed=high-speed (ignored: readonly/unsupported)"
fi

mkdir -p "$GADGET/strings/0x409" 2>/dev/null || true
write_desc "$GADGET/strings/0x409/manufacturer" "Apple Inc." || true
write_desc "$GADGET/strings/0x409/product" "iPhone" || true
write_desc "$GADGET/strings/0x409/serialnumber" "00008110001a2b3c4d5e6f7a" || true

mkdir -p "$GADGET/os_desc" 2>/dev/null || true
write_desc "$GADGET/os_desc/use" "0" || true

mkdir -p "$CONFIG_DIR/strings/0x409" 2>/dev/null || true
write_desc "$CONFIG_DIR/bmAttributes" "0xC0" || true
write_desc "$CONFIG_DIR/MaxPower" "500" || true

if [ "$USB_PROFILE" = "iphone" ]; then
    CONFIG_STR="PTP + Apple Mobile Device"
else
    CONFIG_STR="iAP Interface"
fi
# ALWAYS overwrite the configuration string (no ! -s guard).
write_desc "$CONFIG_DIR/strings/0x409/configuration" "$CONFIG_STR" || true

log "Apple descriptors configured: idVendor=0x05AC idProduct=0x12A8 bcdUSB=0x0200 bcdDevice=0x1208 bDeviceClass=0x00 bDeviceSubClass=0x00 bDeviceProtocol=0x00 max_speed=high-speed manufacturer='Apple Inc.' product='iPhone' serialnumber=00008110001a2b3c4d5e6f7a os_desc/use=0 bmAttributes=0xC0 MaxPower=500 configuration='$CONFIG_STR' (profile=$USB_PROFILE)"

# Link ffs.iap2 as configs/b.1/f1.
if LN_ERR=$(ln -s /config/usb_gadget/g1/functions/ffs.iap2 "$CONFIG_DIR/f1" 2>&1); then
    :
else
    log "WARN: ln -s /config/usb_gadget/g1/functions/ffs.iap2 to $CONFIG_DIR/f1 failed: ${LN_ERR:-unknown error}"
fi

# Bind UDC.
UDC_ERR=$(echo "$UDC_NAME" > "$GADGET/UDC" 2>&1)
UDC_RC=$?
if [ "$UDC_RC" -eq 0 ]; then
    log "UDC bound: $UDC_NAME"
else
    log "ERROR: failed to bind UDC $UDC_NAME: ${UDC_ERR:-unknown error}"
    restore_now "UDC bind failure"
    exit 1
fi

# ---------------------------------------------------------------------------
# Watchdog loop: keep process alive until timeout or termination signal.
# ---------------------------------------------------------------------------
START_TS=$(date +%s)
END_TS=$((START_TS + TIMEOUT))
log "CarPlay USB active; watchdog will auto-restore in ${TIMEOUT}s"

while :; do
    NOW_TS=$(date +%s)
    if [ "$NOW_TS" -ge "$END_TS" ]; then
        restore_now "watchdog timeout after ${TIMEOUT}s"
        exit 0
    fi
    if [ -n "$DPID" ] && ! kill -0 "$DPID" 2>/dev/null; then
        log "daemon pid=$DPID exited"
        if [ -f "$ROLE_MARKER" ]; then
            log "daemon exited after Role Switch; host mode kept until watchdog"
        else
            log "daemon exited before Role Switch; restoring immediately"
            restore_now "daemon exited unexpectedly"
            exit 1
        fi
        DPID=""
    fi
    sleep 1
done
