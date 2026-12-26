#!/system/bin/sh
# Restore the phone's user-selected (FHD) display resolution after OCar's
# CarCast startup changes oplus_customize_screen_resolution_adjust to QHD.
SD=/data/local/tmp/carplay
A=$(cat $SD/ocar_saved_adjust_secure 2>/dev/null)
B=$(cat $SD/ocar_saved_adjust_system 2>/dev/null)
D=$(cat $SD/ocar_saved_density 2>/dev/null)
case "$A" in ''|*[!0-9]*) A=2;; esac
case "$B" in ''|*[!0-9]*) B=$A;; esac
case "$D" in ''|*[!0-9]*) D=480;; esac
settings put secure oplus_customize_screen_resolution_adjust $A
settings put system oplus_customize_screen_resolution_adjust $B
# ColorOS applies the display-mode switch asynchronously; reapplying density
# after the switch avoids it being wiped back to the physical 640dpi value.
sleep 1
wm density $D
sleep 1
wm density $D
