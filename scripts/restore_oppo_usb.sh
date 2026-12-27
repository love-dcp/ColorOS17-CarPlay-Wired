#!/system/bin/sh
# restore_oppo_usb.sh
# One-shot recovery script: stop CarPlay daemon, switch USB Role back to
# device/peripheral, restore original OPPO gadget VID/PID, relink ffs.adb as
# configs/b.1/f1 and rebind a600000.dwc3 so wired ADB comes back.
#
# Safe to run repeatedly and from any state (including after reboots).

set -u

GADGET=/config/usb_gadget/g1
CONFIG_DIR="$GADGET/configs/b.1"
UDC_NAME="a600000.dwc3"
FFS_IAP2_MOUNT=/dev/usb-ffs/iap2
FFS_ADB_MOUNT=/dev/usb-ffs/adb
CARPLAY_DIR=/data/local/tmp/carplay
STATE_FILE="$CARPLAY_DIR/usb_state.env"
LOG_FILE="$CARPLAY_DIR/restore.log"

ROLE_NODE_1=/sys/class/usb_role/a600000.ssusb-role-switch/role
ROLE_NODE_2=/sys/devices/platform/soc/a600000.ssusb/mode
ROLE_NODE_3=/sys/class/typec/port0/data_role

mkdir -p "$CARPLAY_DIR" 2>/dev/null || true
# Multiple teardown paths (start_carplay_wired trap, apk_session cleanup and
# the OcarCastHost exit guard) can invoke this script at the same time.  They
# used to interleave setprop/UDC writes and leave the gadget half-restored
# (Windows then enumerates OPPO 22d9:2769 without an ADB interface).
exec 9>"$CARPLAY_DIR/restore.lock" 2>/dev/null || true
flock -w 20 9 2>/dev/null || true
log() {
    echo "[$(date '+%Y-%m-%d %H:%M:%S')] [restore] $*" >> "$LOG_FILE" 2>/dev/null || true
    echo "[restore] $*"
}

ORIG_IDVENDOR="0x22d9"
ORIG_IDPRODUCT="0x2769"
ORIG_UDC="$UDC_NAME"
ORIG_USB_CONFIG="adb"
ORIG_LINKS=""
ORIG_BCDDEVICE="0x0606"
ORIG_BCDUSB="0x0210"
ORIG_MAX_SPEED="super-speed-plus"
ORIG_MANUFACTURER="OPPO"
ORIG_PRODUCT="OPPO Find X8 Ultra"
ORIG_SERIAL="95c2d261"
ORIG_CONFIG_STR="adb"
ORIG_MAXPOWER="900"
ORIG_BMATTRIBUTES="0x80"
ORIG_OS_DESC_USE="1"
if [ -f "$STATE_FILE" ]; then
    # shellcheck disable=SC1090
    . "$STATE_FILE" 2>/dev/null || true
fi
[ -n "${ORIG_IDVENDOR:-}" ] || ORIG_IDVENDOR="0x22d9"
[ -n "${ORIG_IDPRODUCT:-}" ] || ORIG_IDPRODUCT="0x2769"
[ -n "${ORIG_UDC:-}" ] || ORIG_UDC="$UDC_NAME"
ORIG_USB_CONFIG="${ORIG_USB_CONFIG:-adb}"
[ -n "${ORIG_BCDDEVICE:-}" ] || ORIG_BCDDEVICE="0x0606"
[ -n "${ORIG_BCDUSB:-}" ] || ORIG_BCDUSB="0x0210"
[ -n "${ORIG_MAX_SPEED:-}" ] || ORIG_MAX_SPEED="super-speed-plus"
[ -n "${ORIG_MANUFACTURER:-}" ] || ORIG_MANUFACTURER="OPPO"
[ -n "${ORIG_PRODUCT:-}" ] || ORIG_PRODUCT="OPPO Find X8 Ultra"
[ -n "${ORIG_SERIAL:-}" ] || ORIG_SERIAL="95c2d261"
[ -n "${ORIG_CONFIG_STR:-}" ] || ORIG_CONFIG_STR="adb"
[ -n "${ORIG_MAXPOWER:-}" ] || ORIG_MAXPOWER="900"
[ -n "${ORIG_BMATTRIBUTES:-}" ] || ORIG_BMATTRIBUTES="0x80"
[ -n "${ORIG_OS_DESC_USE:-}" ] || ORIG_OS_DESC_USE="1"

# Sanitize AOA/Apple IDs and accessory configs captured from a partial run.
case "$ORIG_IDVENDOR" in
    0x18d1|0x18D1|0x05ac|0x05AC)
        ORIG_IDVENDOR="0x22d9"
        ORIG_IDPRODUCT="0x2769"
        ;;
esac
case "$ORIG_IDPRODUCT" in
    0x18d1|0x18D1|0x05ac|0x05AC)
        ORIG_IDVENDOR="0x22d9"
        ORIG_IDPRODUCT="0x2765"
        ;;
esac
case "$ORIG_USB_CONFIG" in
    ''|none|*accessory*|adb)
        # adb-only mode enumerates as a single-interface WinUSB device on
        # Windows and adb.exe cannot see it; always restore the composite
        # mtp,adb mode instead.
        ORIG_USB_CONFIG="mtp,adb"
        ;;
esac
# OPPO composite MTP+ADB uses PID 0x2765. The old saved state captured
# 0x2769 (ADB-only single-interface mode); setting 0x2769 while init binds
# mtp,adb leaves Windows with 22d9:2769 and no ADB interface. Force the
# composite PID whenever restoring mtp,adb.
case "$ORIG_USB_CONFIG" in
    *mtp*adb*|*adb*mtp*)
        ORIG_IDVENDOR="0x22d9"
        ORIG_IDPRODUCT="0x2765"
        ;;
esac

# Sanitize Apple/CarPlay descriptor values captured from a partial run.
case "$ORIG_BCDDEVICE" in
    ''|0x1208|0X1208|*[Aa]pple*) ORIG_BCDDEVICE="0x0606" ;;
esac
case "$ORIG_BCDUSB" in
    ''|0x0200|0X0200|*[Aa]pple*) ORIG_BCDUSB="0x0210" ;;
esac
case "$ORIG_MAX_SPEED" in
    ''|high-speed) ORIG_MAX_SPEED="super-speed-plus" ;;
esac
case "$ORIG_MANUFACTURER" in
    ''|*[Aa]pple*) ORIG_MANUFACTURER="OPPO" ;;
esac
case "$ORIG_PRODUCT" in
    ''|*[Ii][Pp]hone*|*[Aa]pple*|*PTP*|*iAP*) ORIG_PRODUCT="OPPO Find X8 Ultra" ;;
esac
case "$ORIG_SERIAL" in
    ''|00008110001a2b3c4d5e6f7a|00008110001A2B3C4D5E6F7A|0123456789ABCDEF) ORIG_SERIAL="95c2d261" ;;
esac
case "$ORIG_CONFIG_STR" in
    ''|*[Cc]ar[Pp]lay*|*[Aa]pple*|[Ii][Pp]hone*|*iAP*|*PTP*) ORIG_CONFIG_STR="adb" ;;
esac
case "$ORIG_MAXPOWER" in
    ''|500) ORIG_MAXPOWER="900" ;;
esac
case "$ORIG_BMATTRIBUTES" in
    ''|0xC0|0xc0) ORIG_BMATTRIBUTES="0x80" ;;
esac
case "$ORIG_OS_DESC_USE" in
    ''|0) ORIG_OS_DESC_USE="1" ;;
esac
[ -n "$ORIG_BCDDEVICE" ] || ORIG_BCDDEVICE="0x0606"
[ -n "$ORIG_BCDUSB" ] || ORIG_BCDUSB="0x0210"
[ -n "$ORIG_MAX_SPEED" ] || ORIG_MAX_SPEED="super-speed-plus"
[ -n "$ORIG_MANUFACTURER" ] || ORIG_MANUFACTURER="OPPO"
[ -n "$ORIG_PRODUCT" ] || ORIG_PRODUCT="OPPO Find X8 Ultra"
[ -n "$ORIG_SERIAL" ] || ORIG_SERIAL="95c2d261"
[ -n "$ORIG_CONFIG_STR" ] || ORIG_CONFIG_STR="adb"
[ -n "$ORIG_MAXPOWER" ] || ORIG_MAXPOWER="900"
[ -n "$ORIG_BMATTRIBUTES" ] || ORIG_BMATTRIBUTES="0x80"
[ -n "$ORIG_OS_DESC_USE" ] || ORIG_OS_DESC_USE="1"

log "begin restore (VID=$ORIG_IDVENDOR PID=$ORIG_IDPRODUCT UDC=$ORIG_UDC usb_config=$ORIG_USB_CONFIG bcdDevice=$ORIG_BCDDEVICE bcdUSB=$ORIG_BCDUSB max_speed=$ORIG_MAX_SPEED manufacturer=$ORIG_MANUFACTURER product=$ORIG_PRODUCT serial=$ORIG_SERIAL config_str=$ORIG_CONFIG_STR MaxPower=$ORIG_MAXPOWER bmAttributes=$ORIG_BMATTRIBUTES os_desc_use=$ORIG_OS_DESC_USE)"

# ---------------------------------------------------------------------------
# 1) Kill carplay_usb_daemon
# ---------------------------------------------------------------------------
if [ -f "$CARPLAY_DIR/daemon.pid" ]; then
    DPID=$(cat "$CARPLAY_DIR/daemon.pid" 2>/dev/null || true)
    if [ -n "${DPID:-}" ]; then
        kill -TERM "$DPID" 2>/dev/null || true
    fi
    rm -f "$CARPLAY_DIR/daemon.pid"
fi
pkill -TERM -f carplay_usb_daemon 2>/dev/null || true
sleep 0.2
pkill -KILL -f carplay_usb_daemon 2>/dev/null || true
log "carplay_usb_daemon stopped"

# ---------------------------------------------------------------------------
# 2) Switch USB Role back to device / peripheral
# ---------------------------------------------------------------------------
write_role() {
    node="$1"
    value="$2"
    if [ -e "$node" ]; then
        if echo "$value" > "$node" 2>/dev/null; then
            log "role: $node <- $value"
        else
            log "role: write failed $node <- $value"
        fi
    else
        log "role: node absent $node"
    fi
}

# Detach gadget before touching configfs.
if [ -d "$GADGET" ]; then
    if ! echo "none" > "$GADGET/UDC" 2>/dev/null; then
        echo "" > "$GADGET/UDC" 2>/dev/null || true
    fi
fi

write_role "$ROLE_NODE_1" "device"
write_role "$ROLE_NODE_2" "peripheral"
write_role "$ROLE_NODE_3" "device"

# ---------------------------------------------------------------------------
# 3) Unmount iAP2 FunctionFS and remove config symlinks
# ---------------------------------------------------------------------------
if grep -q " $FFS_IAP2_MOUNT " /proc/mounts 2>/dev/null; then
    umount "$FFS_IAP2_MOUNT" 2>/dev/null || umount -l "$FFS_IAP2_MOUNT" 2>/dev/null || true
    log "unmounted $FFS_IAP2_MOUNT"
fi

if [ -d "$CONFIG_DIR" ]; then
    for link in "$CONFIG_DIR"/f*; do
        if [ -L "$link" ] || [ -e "$link" ]; then
            rm -f "$link" 2>/dev/null || true
        fi
    done
    log "removed config function symlinks"
fi
rm -f "$GADGET/os_desc/b.1" 2>/dev/null || true

# Remove composite CarPlay configurations added by the daemon (b.2..b.6) and
# the kernel ncm functions, so the Android init USB restore binds cleanly.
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
log "cleaned composite CarPlay configs (b.2..b.6) and ncm functions"

# ---------------------------------------------------------------------------
# 4) Restore OPPO VID/PID, relink ffs.adb, rebind UDC
# ---------------------------------------------------------------------------
if [ -d "$GADGET" ]; then
    echo "$ORIG_IDVENDOR" > "$GADGET/idVendor" 2>/dev/null || log "idVendor write failed"
    echo "$ORIG_IDPRODUCT" > "$GADGET/idProduct" 2>/dev/null || log "idProduct write failed"
    log "restored idVendor=$ORIG_IDVENDOR idProduct=$ORIG_IDPRODUCT"

    echo "$ORIG_BCDDEVICE" > "$GADGET/bcdDevice" 2>/dev/null || log "WARN: bcdDevice write failed"
    echo "$ORIG_BCDUSB" > "$GADGET/bcdUSB" 2>/dev/null || log "WARN: bcdUSB write failed"
    if echo "$ORIG_MAX_SPEED" > "$GADGET/max_speed" 2>/dev/null; then
        log "restored max_speed=$ORIG_MAX_SPEED"
    else
        log "WARN: max_speed write failed (readonly/unsupported), wanted $ORIG_MAX_SPEED"
    fi
    mkdir -p "$GADGET/strings/0x409" 2>/dev/null || true
    echo "$ORIG_MANUFACTURER" > "$GADGET/strings/0x409/manufacturer" 2>/dev/null || log "WARN: manufacturer write failed"
    echo "$ORIG_PRODUCT" > "$GADGET/strings/0x409/product" 2>/dev/null || log "WARN: product write failed"
    echo "$ORIG_SERIAL" > "$GADGET/strings/0x409/serialnumber" 2>/dev/null || log "WARN: serialnumber write failed"
    mkdir -p "$GADGET/os_desc" 2>/dev/null || true
    echo "$ORIG_OS_DESC_USE" > "$GADGET/os_desc/use" 2>/dev/null || log "WARN: os_desc/use write failed"
    mkdir -p "$CONFIG_DIR/strings/0x409" 2>/dev/null || true
    # Always overwrite the configuration string (removes any CarPlay/Apple string).
    echo "$ORIG_CONFIG_STR" > "$CONFIG_DIR/strings/0x409/configuration" 2>/dev/null || log "WARN: configuration string write failed"
    echo "$ORIG_MAXPOWER" > "$CONFIG_DIR/MaxPower" 2>/dev/null || log "WARN: MaxPower write failed"
    echo "$ORIG_BMATTRIBUTES" > "$CONFIG_DIR/bmAttributes" 2>/dev/null || log "WARN: bmAttributes write failed"
    log "restored descriptors: bcdDevice=$ORIG_BCDDEVICE bcdUSB=$ORIG_BCDUSB max_speed=$ORIG_MAX_SPEED manufacturer=$ORIG_MANUFACTURER product=$ORIG_PRODUCT serial=$ORIG_SERIAL configuration=$ORIG_CONFIG_STR MaxPower=$ORIG_MAXPOWER bmAttributes=$ORIG_BMATTRIBUTES os_desc/use=$ORIG_OS_DESC_USE"

    # Discover the original adb launcher name if the state file had no link list.
    if [ ! -d "$GADGET/functions/ffs.adb" ]; then
        if mkdir -p "$GADGET/functions/ffs.adb" 2>/dev/null; then
            log "ensured functions/ffs.adb"
        else
            log "WARN: could not create functions/ffs.adb"
        fi
    fi

    # Ensure the adb FunctionFS mount exists.
    mkdir -p "$FFS_ADB_MOUNT" 2>/dev/null || true
    if [ -d "$FFS_ADB_MOUNT" ] && ! grep -q " $FFS_ADB_MOUNT " /proc/mounts 2>/dev/null; then
        mount -t functionfs adb "$FFS_ADB_MOUNT" 2>/dev/null || log "WARN: mount adb functionfs failed"
    fi

    mkdir -p "$CONFIG_DIR" 2>/dev/null || true
    mkdir -p "$CONFIG_DIR/strings/0x409" 2>/dev/null || true

    # Restore UDC through Android init using the saved non-accessory config.
    # Keep persist.sys.usb.config in sync: ColorOS reuses that persistent
    # value when the cable is moved from the car back to a PC.  Setting only
    # sys.usb.config leaves ADB unavailable on the next PC connection until
    # the user manually runs these two setprop commands.
    setprop persist.sys.usb.config "$ORIG_USB_CONFIG" 2>/dev/null || true
    setprop sys.usb.config none 2>/dev/null || true
    sleep 0.3
    setprop sys.usb.config "$ORIG_USB_CONFIG" 2>/dev/null || true

    # Poll up to 2.5s for init to bind the UDC.
    UDC_READ=""
    i=0
    while [ "$i" -lt 25 ]; do
        UDC_READ=$(cat "$GADGET/UDC" 2>/dev/null | tr -d ' \r\n')
        if [ -n "$UDC_READ" ]; then
            break
        fi
        usleep 100000 2>/dev/null || sleep 0.1 2>/dev/null || sleep 1
        i=$((i + 1))
    done

    # Re-assert both properties once init has bound the UDC; some vendor
    # services rewrite sys.usb.config during the transition.
    setprop persist.sys.usb.config "$ORIG_USB_CONFIG" 2>/dev/null || true
    setprop sys.usb.config "$ORIG_USB_CONFIG" 2>/dev/null || true

    if [ -n "$UDC_READ" ]; then
        log "UDC rebound via init ($ORIG_USB_CONFIG): $UDC_READ"
        log "persist.sys.usb.config=$(getprop persist.sys.usb.config 2>/dev/null) sys.usb.config=$(getprop sys.usb.config 2>/dev/null)"
    else
        log "WARN: init did not bind UDC within 2.5s; manual fallback"
        for link in "$CONFIG_DIR"/f*; do
            if [ -L "$link" ] || [ -e "$link" ]; then
                rm -f "$link" 2>/dev/null || true
            fi
        done
        ln -s /config/usb_gadget/g1/functions/ffs.adb "$CONFIG_DIR/f1" 2>/dev/null || \
            log "ERROR: failed to create ffs.adb config symlink"
        if echo "$ORIG_UDC" > "$GADGET/UDC" 2>/dev/null; then
            log "UDC rebound (manual): $ORIG_UDC"
        else
            log "WARN: direct UDC write failed, retrying with default $UDC_NAME"
            echo "$UDC_NAME" > "$GADGET/UDC" 2>/dev/null || log "ERROR: UDC bind failed"
        fi
    fi
fi

# Best-effort delayed adbd restart so the USB ADB transport reopens cleanly.
# Close lock fd 9 in the background child so the next restore is not blocked
# while this sleeps.
(
    sleep 2
    state=$(getprop init.svc.adbd 2>/dev/null || echo "")
    if [ "$state" = "running" ]; then
        setprop ctl.restart adbd 2>/dev/null || true
    else
        start adbd 2>/dev/null || setprop ctl.start adbd 2>/dev/null || true
    fi
) 9>&- >/dev/null 2>&1 &

# Restore display/UI overrides used while streaming the Car+ / CarPlay UI.
# Do NOT reset wm size/density here: the phone's resolution and density are
# restored by restore_phone_resolution.sh AFTER USB/OCar teardown, otherwise
# 'wm density reset' wipes the FHD 480dpi override restored by the guard.
am force-stop com.oplus.ocar >/dev/null 2>&1 || true
am force-stop com.n.carplayui >/dev/null 2>&1 || true
settings put system accelerometer_rotation 1 >/dev/null 2>&1 || true
settings put system user_rotation 0 >/dev/null 2>&1 || true
input keyevent KEYCODE_WAKEUP >/dev/null 2>&1 || true
input keyevent KEYCODE_HOME >/dev/null 2>&1 || true

log "restore complete"
exit 0
