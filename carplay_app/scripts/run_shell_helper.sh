#!/system/bin/sh
export CLASSPATH=/data/local/tmp/carplay/ocarhost.dex
/system/bin/app_process /system/bin com.n.ocarhost.OcarCastHost "$@" 2>>/data/local/tmp/carplay/ocarhost.log &
pid=$!
sleep 2
if kill -0 "$pid" 2>/dev/null; then
    wait "$pid"
    exit 0
fi
exit 1
