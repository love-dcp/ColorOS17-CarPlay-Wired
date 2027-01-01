#!/system/bin/sh
export CLASSPATH=/data/local/tmp/carplay/ocarhost.dex
exec /system/bin/app_process /system/bin com.n.ocarhost.OcarCastHost 1920 1080 160 6000000 30
