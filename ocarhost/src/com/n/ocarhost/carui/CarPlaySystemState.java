package com.n.ocarhost.carui;

import android.app.AlarmManager;
import android.content.ComponentName;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.SystemClock;
import android.provider.CalendarContract;
import android.telephony.SignalStrength;
import android.telephony.TelephonyManager;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;

/** Off-thread system state collector (clock, status, real media session state). */
public final class CarPlaySystemState {
    private static final String[] WEEKDAYS = {
            "周日", "周一", "周二", "周三", "周四", "周五", "周六"
    };

    public interface Listener {
        void onStateChanged(Snapshot snapshot);
    }

    public static final class Snapshot {
        public final String timeText;
        public final String weekdayText;
        public final String dayText;
        public final String dateText;
        public final int batteryPct;
        public final boolean charging;
        public final boolean wifiConnected;
        public final int signalLevel;
        public final String mediaTitle;
        public final String mediaArtist;
        public final boolean mediaPlaying;
        public final String mediaPkg;
        public final long mediaPosMs;
        public final long mediaDurMs;
        public final long mediaPosAtMs;
        public final long snapshotUptimeMs;
        public final String calEventTitle;
        public final String calEventTime;
        public final int calEventColor;
        public final String calEvent2Title;
        public final String calEvent2Time;
        public final int calEvent2Color;
        public final float batteryTempC;
        public final String nextAlarmText;

        public Snapshot(String timeText, String weekdayText, String dayText,
                        String dateText, int batteryPct, boolean charging,
                        boolean wifiConnected, int signalLevel,
                        String mediaTitle, String mediaArtist,
                        boolean mediaPlaying, String mediaPkg,
                        long mediaPosMs, long mediaDurMs, long mediaPosAtMs) {
            this(timeText, weekdayText, dayText, dateText,
                    batteryPct, charging, wifiConnected, signalLevel,
                    mediaTitle, mediaArtist, mediaPlaying, mediaPkg,
                    mediaPosMs, mediaDurMs, mediaPosAtMs, "", "", 0, "", "", 0, 0f, "");
        }

        public Snapshot(String timeText, String weekdayText, String dayText,
                        String dateText, int batteryPct, boolean charging,
                        boolean wifiConnected, int signalLevel,
                        String mediaTitle, String mediaArtist,
                        boolean mediaPlaying, String mediaPkg,
                        long mediaPosMs, long mediaDurMs, long mediaPosAtMs,
                        String calEventTitle, String calEventTime, int calEventColor) {
            this(timeText, weekdayText, dayText, dateText,
                    batteryPct, charging, wifiConnected, signalLevel,
                    mediaTitle, mediaArtist, mediaPlaying, mediaPkg,
                    mediaPosMs, mediaDurMs, mediaPosAtMs,
                    calEventTitle, calEventTime, calEventColor, "", "", 0, 0f, "");
        }

        public Snapshot(String timeText, String weekdayText, String dayText,
                        String dateText, int batteryPct, boolean charging,
                        boolean wifiConnected, int signalLevel,
                        String mediaTitle, String mediaArtist,
                        boolean mediaPlaying, String mediaPkg,
                        long mediaPosMs, long mediaDurMs, long mediaPosAtMs,
                        String calEventTitle, String calEventTime, int calEventColor,
                        String calEvent2Title, String calEvent2Time, int calEvent2Color) {
            this(timeText, weekdayText, dayText, dateText,
                    batteryPct, charging, wifiConnected, signalLevel,
                    mediaTitle, mediaArtist, mediaPlaying, mediaPkg,
                    mediaPosMs, mediaDurMs, mediaPosAtMs,
                    calEventTitle, calEventTime, calEventColor,
                    calEvent2Title, calEvent2Time, calEvent2Color, 0f, "");
        }

        public Snapshot(String timeText, String weekdayText, String dayText,
                        String dateText, int batteryPct, boolean charging,
                        boolean wifiConnected, int signalLevel,
                        String mediaTitle, String mediaArtist,
                        boolean mediaPlaying, String mediaPkg,
                        long mediaPosMs, long mediaDurMs, long mediaPosAtMs,
                        String calEventTitle, String calEventTime, int calEventColor,
                        String calEvent2Title, String calEvent2Time, int calEvent2Color,
                        float batteryTempC) {
            this(timeText, weekdayText, dayText, dateText,
                    batteryPct, charging, wifiConnected, signalLevel,
                    mediaTitle, mediaArtist, mediaPlaying, mediaPkg,
                    mediaPosMs, mediaDurMs, mediaPosAtMs,
                    calEventTitle, calEventTime, calEventColor,
                    calEvent2Title, calEvent2Time, calEvent2Color,
                    batteryTempC, "");
        }

        public Snapshot(String timeText, String weekdayText, String dayText,
                        String dateText, int batteryPct, boolean charging,
                        boolean wifiConnected, int signalLevel,
                        String mediaTitle, String mediaArtist,
                        boolean mediaPlaying, String mediaPkg,
                        long mediaPosMs, long mediaDurMs, long mediaPosAtMs,
                        String calEventTitle, String calEventTime, int calEventColor,
                        String calEvent2Title, String calEvent2Time, int calEvent2Color,
                        float batteryTempC, String nextAlarmText) {
            this.timeText = timeText;
            this.weekdayText = weekdayText;
            this.dayText = dayText;
            this.dateText = dateText;
            this.batteryPct = batteryPct;
            this.charging = charging;
            this.wifiConnected = wifiConnected;
            this.signalLevel = signalLevel;
            this.mediaTitle = mediaTitle;
            this.mediaArtist = mediaArtist;
            this.mediaPlaying = mediaPlaying;
            this.mediaPkg = mediaPkg;
            this.mediaPosMs = mediaPosMs;
            this.mediaDurMs = mediaDurMs;
            this.mediaPosAtMs = mediaPosAtMs;
            this.snapshotUptimeMs = mediaPosAtMs;
            this.calEventTitle = calEventTitle;
            this.calEventTime = calEventTime;
            this.calEventColor = calEventColor;
            this.calEvent2Title = calEvent2Title;
            this.calEvent2Time = calEvent2Time;
            this.calEvent2Color = calEvent2Color;
            this.batteryTempC = batteryTempC;
            this.nextAlarmText = nextAlarmText == null ? "" : nextAlarmText;
        }

        public Snapshot withPlaying(boolean playing, long posAtMs) {
            return new Snapshot(timeText, weekdayText, dayText, dateText,
                    batteryPct, charging, wifiConnected, signalLevel,
                    mediaTitle, mediaArtist, playing, mediaPkg,
                    mediaPosMs, mediaDurMs, posAtMs,
                    calEventTitle, calEventTime, calEventColor,
                    calEvent2Title, calEvent2Time, calEvent2Color,
                    batteryTempC, nextAlarmText);
        }
    }

    private final Context appContext;
    private volatile Snapshot current;
    private volatile boolean running;
    private volatile int generation;
    private Thread worker;
    private volatile Listener listener;

    private boolean useDumpsys;
    private long lastDumpsysMs;
    private String lastDumpTitle = "";
    private String lastDumpArtist = "";
    private String lastDumpPkg = "";
    private boolean lastDumpPlaying;
    private long lastDumpPosMs;
    private long lastDumpDurMs;
    private long lastDumpAtMs;

    private long lastCalQueryMs;
    private String cachedCalTitle = "";
    private String cachedCalTime = "";
    private int cachedCalColor = 0;
    private String cachedCal2Title = "";
    private String cachedCal2Time = "";
    private int cachedCal2Color = 0;

    private long lastAlarmQueryMs;
    private String cachedAlarmText = "";
    private long cachedTimerElapsedMs = -1L;
    private long cachedAlarmWallMs = -1L;

    public CarPlaySystemState(Context context) {
        Context app = context.getApplicationContext();
        appContext = app != null ? app : context;
        current = buildDefaultSnapshot();
    }

    public Snapshot getCurrent() {
        return current;
    }

    public void setListener(Listener l) {
        listener = l;
    }

    public synchronized void start() {
        if (running) return;
        running = true;
        final int myGeneration = ++generation;
        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                while (running && generation == myGeneration) {
                    try {
                        Snapshot s = collect();
                        if (!running || generation != myGeneration) break;
                        current = s;
                        Listener l = listener;
                        if (l != null) l.onStateChanged(s);
                    } catch (Throwable ignored) {
                    }
                    try {
                        Thread.sleep(2000L);
                    } catch (InterruptedException ie) {
                        if (!running || generation != myGeneration) break;
                    }
                }
            }
        }, "carplay-state");
        worker.setDaemon(true);
        worker.start();
    }

    public synchronized void stop() {
        running = false;
        generation++;
        if (worker != null) {
            worker.interrupt();
            worker = null;
        }
    }

    public void sendMediaPrev() {
        sendMediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS);
    }

    public void sendMediaNext() {
        sendMediaKey(android.view.KeyEvent.KEYCODE_MEDIA_NEXT);
    }

    public void sendMediaPlayPause() {
        sendMediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
        Snapshot c = current;
        if (c != null) {
            Snapshot n = c.withPlaying(!c.mediaPlaying, SystemClock.uptimeMillis());
            current = n;
            Listener l = listener;
            if (l != null) l.onStateChanged(n);
        }
    }

    private boolean sendMediaKey(int keyCode) {
        try {
            AudioManager am = (AudioManager) appContext.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return false;
            am.dispatchMediaKeyEvent(new android.view.KeyEvent(
                    android.view.KeyEvent.ACTION_DOWN, keyCode));
            am.dispatchMediaKeyEvent(new android.view.KeyEvent(
                    android.view.KeyEvent.ACTION_UP, keyCode));
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private Snapshot buildDefaultSnapshot() {
        Calendar cal = Calendar.getInstance();
        int hour = cal.get(Calendar.HOUR_OF_DAY);
        int minute = cal.get(Calendar.MINUTE);
        int day = cal.get(Calendar.DAY_OF_MONTH);
        int month = cal.get(Calendar.MONTH) + 1;
        String weekday = WEEKDAYS[cal.get(Calendar.DAY_OF_WEEK) - 1];
        String time = String.format(Locale.US, "%02d:%02d", hour, minute);
        String date = month + "月" + day + "日 " + weekday;
        long now = SystemClock.uptimeMillis();
        return new Snapshot(time, weekday, Integer.toString(day), date,
                80, false, false, 2,
                "未在播放", "打开音乐开始播放", false, "", 0L, 0L, now);
    }

    private void refreshCalendarIfNeeded(long nowUptimeMs) {
        if (lastCalQueryMs != 0L && nowUptimeMs - lastCalQueryMs < 30000L) return;
        lastCalQueryMs = nowUptimeMs;
        Cursor cursor = null;
        try {
            long nowMs = System.currentTimeMillis();
            Uri.Builder builder = CalendarContract.Instances.CONTENT_URI.buildUpon();
            ContentUris.appendId(builder, nowMs - 15 * 60 * 1000L);
            ContentUris.appendId(builder, nowMs + 7L * 24L * 60L * 60L * 1000L);
            String[] projection = new String[]{
                    CalendarContract.Instances.TITLE,
                    CalendarContract.Instances.BEGIN,
                    CalendarContract.Instances.END,
                    CalendarContract.Instances.ALL_DAY,
                    CalendarContract.Instances.EVENT_LOCATION,
                    CalendarContract.Instances.DISPLAY_COLOR,
                    CalendarContract.Instances.SELF_ATTENDEE_STATUS
            };
            cursor = appContext.getContentResolver().query(
                    builder.build(), projection, null, null,
                    CalendarContract.Instances.BEGIN + " ASC");
            cachedCalTitle = "";
            cachedCalTime = "";
            cachedCalColor = 0;
            cachedCal2Title = "";
            cachedCal2Time = "";
            cachedCal2Color = 0;
            if (cursor != null) {
                int iTitle = cursor.getColumnIndex(CalendarContract.Instances.TITLE);
                int iBegin = cursor.getColumnIndex(CalendarContract.Instances.BEGIN);
                int iEnd = cursor.getColumnIndex(CalendarContract.Instances.END);
                int iAllDay = cursor.getColumnIndex(CalendarContract.Instances.ALL_DAY);
                int iLoc = cursor.getColumnIndex(CalendarContract.Instances.EVENT_LOCATION);
                int iColor = cursor.getColumnIndex(CalendarContract.Instances.DISPLAY_COLOR);
                int iStatus = cursor.getColumnIndex(
                        CalendarContract.Instances.SELF_ATTENDEE_STATUS);
                SimpleDateFormat fmt = new SimpleDateFormat("HH:mm", Locale.getDefault());
                Calendar todayCal = Calendar.getInstance();
                todayCal.setTimeInMillis(nowMs);
                Calendar tomorrowCal = Calendar.getInstance();
                tomorrowCal.setTimeInMillis(nowMs);
                tomorrowCal.add(Calendar.DAY_OF_YEAR, 1);
                int found = 0;
                while (cursor.moveToNext() && found < 2) {
                    String title = iTitle >= 0 ? cursor.getString(iTitle) : null;
                    if (title == null || title.trim().length() == 0) continue;
                    int status = iStatus >= 0 ? cursor.getInt(iStatus) : 0;
                    if (status == CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED) {
                        continue;
                    }
                    long end = iEnd >= 0 ? cursor.getLong(iEnd) : 0L;
                    if (end < nowMs) continue;
                    long begin = iBegin >= 0 ? cursor.getLong(iBegin) : nowMs;
                    int allDay = iAllDay >= 0 ? cursor.getInt(iAllDay) : 0;
                    String location = iLoc >= 0 ? cursor.getString(iLoc) : null;
                    int displayColor = iColor >= 0 ? cursor.getInt(iColor) : 0;

                    Calendar beginCal = Calendar.getInstance();
                    beginCal.setTimeInMillis(begin);
                    boolean isToday = beginCal.get(Calendar.YEAR)
                            == todayCal.get(Calendar.YEAR)
                            && beginCal.get(Calendar.DAY_OF_YEAR)
                            == todayCal.get(Calendar.DAY_OF_YEAR);
                    boolean isTomorrow = beginCal.get(Calendar.YEAR)
                            == tomorrowCal.get(Calendar.YEAR)
                            && beginCal.get(Calendar.DAY_OF_YEAR)
                            == tomorrowCal.get(Calendar.DAY_OF_YEAR);
                    String timeText;
                    if (allDay != 0) {
                        if (isToday) {
                            timeText = "今天 全天";
                        } else if (isTomorrow) {
                            timeText = "明天 全天";
                        } else {
                            timeText = (beginCal.get(Calendar.MONTH) + 1)
                                    + "月" + beginCal.get(Calendar.DAY_OF_MONTH)
                                    + "日 全天";
                        }
                    } else if (isToday) {
                        timeText = fmt.format(new java.util.Date(begin))
                                + " - " + fmt.format(new java.util.Date(end));
                    } else if (isTomorrow) {
                        timeText = "明天 " + fmt.format(new java.util.Date(begin))
                                + " - " + fmt.format(new java.util.Date(end));
                    } else {
                        timeText = (beginCal.get(Calendar.MONTH) + 1)
                                + "月" + beginCal.get(Calendar.DAY_OF_MONTH)
                                + "日 " + fmt.format(new java.util.Date(begin));
                    }
                    if (location != null && location.trim().length() > 0) {
                        timeText = timeText + " · " + location.trim();
                    }
                    int color = displayColor != 0
                            ? (0xFF000000 | displayColor) : 0xFFFF3B30;
                    if (found == 0) {
                        cachedCalTitle = title.trim();
                        cachedCalTime = timeText;
                        cachedCalColor = color;
                    } else {
                        cachedCal2Title = title.trim();
                        cachedCal2Time = timeText;
                        cachedCal2Color = color;
                    }
                    found++;
                }
            }
        } catch (Throwable ignored) {
            cachedCalTitle = "";
            cachedCalTime = "";
            cachedCalColor = 0;
            cachedCal2Title = "";
            cachedCal2Time = "";
            cachedCal2Color = 0;
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private void refreshNextAlarmIfNeeded(long nowUptimeMs) {
        long nowMs = System.currentTimeMillis();
        long maxMs = nowMs + 12L * 60L * 60L * 1000L;
        if (lastAlarmQueryMs == 0L || nowUptimeMs - lastAlarmQueryMs >= 4000L) {
            lastAlarmQueryMs = nowUptimeMs;
            cachedTimerElapsedMs = findColorOsTimerElapsed();
            try {
                AlarmManager am = (AlarmManager) appContext.getSystemService(Context.ALARM_SERVICE);
                if (am != null) {
                    AlarmManager.AlarmClockInfo info = am.getNextAlarmClock();
                    if (info != null) {
                        long trigger = info.getTriggerTime();
                        if (trigger > nowMs && trigger <= maxMs) {
                            cachedAlarmWallMs = trigger;
                        } else {
                            cachedAlarmWallMs = -1L;
                        }
                    } else {
                        cachedAlarmWallMs = -1L;
                    }
                } else {
                    cachedAlarmWallMs = -1L;
                }
            } catch (Throwable ignored) {
                cachedAlarmWallMs = -1L;
            }
        }
        long nowEl = SystemClock.elapsedRealtime();
        if (cachedTimerElapsedMs > nowEl
                && cachedTimerElapsedMs <= nowEl + 12L * 60L * 60L * 1000L) {
            cachedAlarmText = formatCountdownLabel(cachedTimerElapsedMs - nowEl);
        } else {
            if (cachedTimerElapsedMs > 0L && cachedTimerElapsedMs <= nowEl) {
                cachedTimerElapsedMs = -1L;
            }
            if (cachedAlarmWallMs > nowMs && cachedAlarmWallMs <= maxMs) {
                cachedAlarmText = formatAlarmLabel(cachedAlarmWallMs);
            } else {
                cachedAlarmWallMs = -1L;
                cachedAlarmText = "";
            }
        }
    }

    private static String formatCountdownLabel(long remMs) {
        long totalSec = (remMs + 999L) / 1000L;
        if (totalSec < 1L) totalSec = 1L;
        long h = totalSec / 3600L;
        long m = (totalSec % 3600L) / 60L;
        long s = totalSec % 60L;
        if (h > 0L) {
            return String.format(Locale.US, "倒计时 %d:%02d:%02d", h, m, s);
        }
        return String.format(Locale.US, "倒计时 %02d:%02d", m, s);
    }

    private static String formatAlarmLabel(long triggerMs) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(triggerMs);
        return String.format(Locale.US, "%02d:%02d 闹钟",
                cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE));
    }

    private long findColorOsTimerElapsed() {
        BufferedReader br = null;
        Process p = null;
        try {
            String cmd = "dumpsys alarm | grep -iE 'TIMER\\.ALERT|TIMER_ALERT|COUNTDOWN|com\\.coloros\\.alarmclock|com\\.oplus\\.alarmclock'";
            ProcessBuilder pb;
            int uid = android.os.Process.myUid();
            if (new java.io.File("/system/bin/su").exists() && uid != 0 && uid != 2000) {
                pb = new ProcessBuilder("/system/bin/su", "-c", cmd);
            } else {
                pb = new ProcessBuilder("/system/bin/sh", "-c", cmd);
            }
            pb.redirectErrorStream(true);
            p = pb.start();
            br = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"));
            long nowEl = SystemClock.elapsedRealtime();
            long maxEl = nowEl + 12L * 60L * 60L * 1000L;
            long bestElapsed = Long.MAX_VALUE;
            String line;
            int lines = 0;
            while ((line = br.readLine()) != null && lines < 500) {
                lines++;
                String trimmed = line.trim();
                if (trimmed.length() == 0) continue;
                if (!trimmed.contains("whenElapsed ")) continue;
                boolean timerIntent = trimmed.contains("TIMER.ALERT")
                        || trimmed.contains("TIMER_ALERT")
                        || trimmed.contains("timer.alert")
                        || trimmed.contains("timer_alert");
                if (!timerIntent) {
                    boolean alarmPkg = trimmed.contains("com.coloros.alarmclock")
                            || trimmed.contains("com.oplus.alarmclock")
                            || trimmed.contains("com.android.deskclock");
                    boolean timerWord = trimmed.contains("Timer")
                            || trimmed.contains("timer")
                            || trimmed.contains("CountDown")
                            || trimmed.contains("countdown");
                    timerIntent = alarmPkg && timerWord && !trimmed.contains("workday");
                }
                if (!timerIntent) continue;
                long whenEl = parseLongField(trimmed, "whenElapsed ", false);
                if (whenEl > nowEl && whenEl <= maxEl && whenEl < bestElapsed) {
                    bestElapsed = whenEl;
                }
            }
            try {
                p.destroy();
            } catch (Throwable ignored) {
            }
            p = null;
            if (bestElapsed < Long.MAX_VALUE) return bestElapsed;
        } catch (Throwable ignored) {
        } finally {
            if (p != null) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
            }
            if (br != null) {
                try {
                    br.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return -1L;
    }

    private Snapshot collect() {
        Calendar cal = Calendar.getInstance();
        int hour = cal.get(Calendar.HOUR_OF_DAY);
        int minute = cal.get(Calendar.MINUTE);
        int day = cal.get(Calendar.DAY_OF_MONTH);
        int month = cal.get(Calendar.MONTH) + 1;
        String weekday = WEEKDAYS[cal.get(Calendar.DAY_OF_WEEK) - 1];
        String timeText = String.format(Locale.US, "%02d:%02d", hour, minute);
        String dayText = Integer.toString(day);
        String dateText = month + "月" + day + "日 " + weekday;

        int batteryPct = 80;
        boolean charging = false;
        float batteryTempC = 0f;
        try {
            BatteryManager bm = (BatteryManager) appContext.getSystemService(
                    Context.BATTERY_SERVICE);
            if (bm != null) {
                int pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
                if (pct >= 0 && pct <= 100) batteryPct = pct;
                if (Build.VERSION.SDK_INT >= 26) {
                    int status = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS);
                    charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                            || status == BatteryManager.BATTERY_STATUS_FULL;
                }
            }
        } catch (Throwable ignored) {
        }
        if (batteryPct < 0) batteryPct = 0;
        if (batteryPct > 100) batteryPct = 100;
        try {
            Intent battery = appContext.registerReceiver(
                    null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (battery != null) {
                int level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
                if (level >= 0 && scale > 0) {
                    batteryPct = Math.round(level * 100f / scale);
                }
                int status = battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                int plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
                charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                        || status == BatteryManager.BATTERY_STATUS_FULL
                        || plugged != 0;
                int tempTenths = battery.getIntExtra(
                        BatteryManager.EXTRA_TEMPERATURE, 0);
                batteryTempC = tempTenths > 0 ? tempTenths / 10f : 0f;
            }
        } catch (Throwable ignored) {
        }

        boolean wifiConnected = false;
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                android.net.Network n = cm.getActiveNetwork();
                if (n != null) {
                    android.net.NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                    wifiConnected = nc != null
                            && nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI);
                }
            }
        } catch (Throwable ignored) {
        }
        if (!wifiConnected) {
            try {
                android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                        appContext.getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    wifiConnected = wm.isWifiEnabled();
                }
            } catch (Throwable ignored) {
            }
        }

        int signalLevel = 2;
        try {
            TelephonyManager tm = (TelephonyManager)
                    appContext.getSystemService(Context.TELEPHONY_SERVICE);
            if (tm != null) {
                SignalStrength ss = tm.getSignalStrength();
                if (ss != null) {
                    int lvl = ss.getLevel();
                    if (lvl >= 0) signalLevel = Math.min(4, lvl);
                }
            }
        } catch (Throwable ignored) {
        }

        boolean musicActive = false;
        try {
            AudioManager am = (AudioManager) appContext.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) musicActive = am.isMusicActive();
        } catch (Throwable ignored) {
        }

        MediaInfo info = new MediaInfo();
        boolean gotSessionInfo = false;
        if (!useDumpsys) {
            try {
                MediaSessionManager msm = (MediaSessionManager)
                        appContext.getSystemService(Context.MEDIA_SESSION_SERVICE);
                if (msm != null) {
                    ComponentName comp = new ComponentName(appContext, CarPlaySystemState.class);
                    List<MediaController> controllers = msm.getActiveSessions(comp);
                    gotSessionInfo = readMediaControllers(controllers, info);
                }
            } catch (SecurityException se) {
                useDumpsys = true;
            } catch (Throwable t) {
                useDumpsys = true;
            }
        }
        if (!gotSessionInfo && useDumpsys) {
            long nowMs = SystemClock.uptimeMillis();
            if (nowMs - lastDumpsysMs >= 2000L || lastDumpsysMs == 0L) {
                lastDumpsysMs = nowMs;
                parseDumpsysMediaSession();
            }
            info.title = lastDumpTitle;
            info.artist = lastDumpArtist;
            info.pkg = lastDumpPkg;
            info.playing = lastDumpPlaying;
            info.posMs = lastDumpPosMs;
            info.durMs = lastDumpDurMs;
            info.posAtMs = lastDumpAtMs > 0L ? lastDumpAtMs : nowMs;
        }
        boolean mediaPlaying = info.playing || musicActive;
        String title = info.title;
        String artist = info.artist;
        String pkg = info.pkg;
        if (title == null || title.length() == 0) {
            title = mediaPlaying ? "正在播放" : "未在播放";
        }
        if (artist == null || artist.length() == 0) {
            artist = mediaPlaying ? "媒体音频" : "打开音乐开始播放";
        }
        if (pkg == null) pkg = "";

        long nowUptime = SystemClock.uptimeMillis();
        refreshCalendarIfNeeded(nowUptime);
        refreshNextAlarmIfNeeded(nowUptime);
        long snapshotAt = info.posAtMs > 0L ? info.posAtMs : nowUptime;
        return new Snapshot(timeText, weekday, dayText, dateText,
                batteryPct, charging, wifiConnected, signalLevel,
                title, artist, mediaPlaying, pkg,
                Math.max(0L, info.posMs), Math.max(0L, info.durMs),
                snapshotAt, cachedCalTitle, cachedCalTime, cachedCalColor,
                cachedCal2Title, cachedCal2Time, cachedCal2Color,
                batteryTempC, cachedAlarmText);
    }

    private static final class MediaInfo {
        String title = "";
        String artist = "";
        String pkg = "";
        boolean playing;
        long posMs;
        long durMs;
        long posAtMs;
    }

    private boolean readMediaControllers(List<MediaController> controllers, MediaInfo out) {
        if (controllers == null || controllers.isEmpty()) return false;
        MediaController bestPlaying = null;
        MediaController bestAny = null;
        for (MediaController mc : controllers) {
            if (mc == null) continue;
            if (bestAny == null) bestAny = mc;
            PlaybackState ps = mc.getPlaybackState();
            if (ps != null && (ps.getState() == PlaybackState.STATE_PLAYING
                    || ps.getState() == PlaybackState.STATE_BUFFERING)) {
                bestPlaying = mc;
                break;
            }
        }
        MediaController chosen = bestPlaying != null ? bestPlaying : bestAny;
        if (chosen == null) return false;
        PlaybackState ps = chosen.getPlaybackState();
        MediaMetadata md = chosen.getMetadata();
        String title = "";
        String artist = "";
        long dur = 0L;
        if (md != null) {
            CharSequence t = md.getText(MediaMetadata.METADATA_KEY_TITLE);
            if (t != null) title = t.toString();
            CharSequence a = md.getText(MediaMetadata.METADATA_KEY_ARTIST);
            if (a == null) a = md.getText(MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
            if (a != null) artist = a.toString();
            dur = md.getLong(MediaMetadata.METADATA_KEY_DURATION);
        }
        boolean playing = false;
        long pos = 0L;
        if (ps != null) {
            int st = ps.getState();
            playing = st == PlaybackState.STATE_PLAYING
                    || st == PlaybackState.STATE_BUFFERING;
            pos = ps.getPosition();
            if (dur <= 0) dur = 0;
        }
        out.title = title;
        out.artist = artist;
        out.pkg = chosen.getPackageName() == null ? "" : chosen.getPackageName();
        out.playing = playing;
        out.posMs = pos > 0 ? pos : 0L;
        out.durMs = dur > 0 ? dur : 0L;
        out.posAtMs = SystemClock.uptimeMillis();
        return title.length() > 0 || playing || artist.length() > 0;
    }

    /** Friendly source-app name for the Now Playing badge and settings UI. */
    public static String pkgToDisplayName(String pkg) {
        if (pkg == null) return "";
        String p = pkg.trim();
        if (p.length() == 0) return "";
        String lower = p.toLowerCase(Locale.US);
        if (lower.contains("qqmusic")) return "QQ音乐";
        if (lower.contains("luna.music") || lower.contains("qishui")) return "汽水音乐";
        if (lower.contains("btm.m.auraplayer")) return "AuraPlay";
        if (lower.contains("netease")) return "网易云音乐";
        if (lower.contains("kugou")) return "酷狗音乐";
        if (lower.contains("kuwo")) return "酷我音乐";
        if (lower.contains("spotify")) return "Spotify";
        if (lower.contains("apple.android.music") || lower.contains("google.android.music")
                || lower.contains("android.music") || lower.contains("miui.player")) {
            return "音乐";
        }
        if (lower.contains("autonavi")) return "高德地图";
        if (lower.equals("com.tencent.mm") || lower.contains("wechat")) return "微信";
        if (lower.contains("bilibili")) return "哔哩哔哩";
        if (lower.contains("kuaishou")) return "快手";
        if (lower.contains("douyin") || lower.contains("aweme")) return "抖音";
        return p;
    }

    private static boolean isPackageToken(String s) {
        if (s == null || s.length() < 3) return false;
        if (s.startsWith("android.")) return false;
        boolean hasDot = false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '.') {
                hasDot = true;
            } else if (!((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
                    || (ch >= '0' && ch <= '9') || ch == '_')) {
                return false;
            }
        }
        if (!hasDot) return false;
        char first = s.charAt(0);
        return (first >= 'a' && first <= 'z') || (first >= 'A' && first <= 'Z');
    }

    private static String extractSessionPackage(String trimmed) {
        int slash = trimmed.indexOf('/');
        int space = trimmed.indexOf(' ');
        if (slash > 0 && (space < 0 || slash < space)) {
            String prefix = trimmed.substring(0, slash);
            if (isPackageToken(prefix)) return prefix;
        }
        if (space > 0) {
            String token = trimmed.substring(0, space);
            if (isPackageToken(token) && trimmed.indexOf("(userId=") > space) {
                return token;
            }
        }
        return null;
    }

    private static long parseLongField(String line, String key, boolean skipBuffered) {
        int from = 0;
        while (true) {
            int idx = line.indexOf(key, from);
            if (idx < 0) return -1L;
            if (skipBuffered && idx >= 9
                    && line.regionMatches(idx - 9, "buffered ", 0, 9)) {
                from = idx + key.length();
                continue;
            }
            int start = idx + key.length();
            int end = start;
            if (end < line.length() && line.charAt(end) == '-') end++;
            int digitsStart = end;
            while (end < line.length() && Character.isDigit(line.charAt(end))) end++;
            if (end > digitsStart) {
                try {
                    return Long.parseLong(line.substring(start, end));
                } catch (Throwable ignored) {
                }
            }
            from = idx + key.length();
        }
    }

    private static String parseStringField(String line, String key) {
        int idx = line.indexOf(key);
        if (idx < 0) return "";
        String rest = line.substring(idx + key.length()).trim();
        int end = rest.length();
        int comma = rest.indexOf(',');
        if (comma >= 0 && comma < end) end = comma;
        int brace = rest.indexOf('}');
        if (brace >= 0 && brace < end) end = brace;
        return rest.substring(0, end).trim();
    }

    private static int sessionScore(int state, boolean hasTitle) {
        if (state == PlaybackState.STATE_PLAYING) return 400 + (hasTitle ? 10 : 0);
        if (state == PlaybackState.STATE_BUFFERING) return 350 + (hasTitle ? 10 : 0);
        if (state == PlaybackState.STATE_PAUSED) return 200 + (hasTitle ? 10 : 0);
        if (hasTitle) return 100;
        return 0;
    }

    private void parseDumpsysMediaSession() {
        BufferedReader br = null;
        Process p = null;
        try {
            ProcessBuilder pb;
            int uid = android.os.Process.myUid();
            if (new java.io.File("/system/bin/su").exists() && uid != 0 && uid != 2000) {
                pb = new ProcessBuilder("/system/bin/su", "-c", "dumpsys media_session");
            } else {
                pb = new ProcessBuilder("/system/bin/sh", "-c", "dumpsys media_session");
            }
            Process proc = pb.redirectErrorStream(true).start();
            p = proc;
            long dumpAt = SystemClock.uptimeMillis();
            br = new BufferedReader(new InputStreamReader(proc.getInputStream(), "UTF-8"));
            String curPkg = "";
            String curTitle = "";
            String curArtist = "";
            long curPos = 0L;
            long curDur = 0L;
            int curState = -1;
            boolean curHasTitle = false;

            String bestPkg = "";
            String bestTitle = "";
            String bestArtist = "";
            long bestPos = 0L;
            long bestDur = 0L;
            int bestState = -1;
            boolean bestHasTitle = false;
            int bestScore = 0;

            String line;
            int lines = 0;
            while ((line = br.readLine()) != null && lines < 1600) {
                lines++;
                String trimmed = line.trim();
                if (trimmed.length() == 0) continue;

                String headerPkg = extractSessionPackage(trimmed);
                if (headerPkg != null) {
                    int score = sessionScore(curState, curHasTitle);
                    if (score > bestScore) {
                        bestScore = score;
                        bestPkg = curPkg;
                        bestTitle = curTitle;
                        bestArtist = curArtist;
                        bestPos = curPos;
                        bestDur = curDur;
                        bestState = curState;
                        bestHasTitle = curHasTitle;
                    }
                    curPkg = headerPkg;
                    curTitle = "";
                    curArtist = "";
                    curPos = 0L;
                    curDur = 0L;
                    curState = -1;
                    curHasTitle = false;
                    continue;
                }

                int pkgIdx = trimmed.indexOf("package=");
                if (pkgIdx >= 0) {
                    int start = pkgIdx + "package=".length();
                    int end = start;
                    while (end < trimmed.length()) {
                        char ch = trimmed.charAt(end);
                        if ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
                                || (ch >= '0' && ch <= '9') || ch == '.' || ch == '_') {
                            end++;
                        } else {
                            break;
                        }
                    }
                    if (end > start) curPkg = trimmed.substring(start, end);
                }

                int psIdx = trimmed.indexOf("PlaybackState {");
                if (psIdx < 0) psIdx = trimmed.indexOf("PlaybackState{");
                if (psIdx >= 0) {
                    int sIdx = trimmed.indexOf("state=", psIdx + 13);
                    if (sIdx >= 0) {
                        int start = sIdx + "state=".length();
                        int end = start;
                        if (end < trimmed.length() && trimmed.charAt(end) == '-') end++;
                        int digitsStart = end;
                        while (end < trimmed.length()
                                && Character.isDigit(trimmed.charAt(end))) end++;
                        if (end > digitsStart) {
                            try {
                                curState = Integer.parseInt(trimmed.substring(start, end));
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                    long pos = parseLongField(trimmed, "position=", true);
                    if (pos >= 0L) curPos = pos;
                    long dur = parseLongField(trimmed, "duration=", false);
                    if (dur > 0L) curDur = dur;
                    continue;
                }

                int descIdx = trimmed.indexOf("description=");
                if (descIdx >= 0) {
                    String desc = trimmed.substring(descIdx + "description=".length()).trim();
                    int brace = desc.indexOf('}');
                    if (brace >= 0) desc = desc.substring(0, brace);
                    desc = desc.trim();
                    if ("null".equalsIgnoreCase(desc)) desc = "";
                    int comma = desc.indexOf(',');
                    if (comma > 0) {
                        curTitle = desc.substring(0, comma).trim();
                        String rest = desc.substring(comma + 1).trim();
                        int comma2 = rest.indexOf(',');
                        curArtist = comma2 > 0 ? rest.substring(0, comma2).trim() : rest;
                    } else if (desc.length() > 0) {
                        curTitle = desc;
                        curArtist = "";
                    }
                    if (curTitle.length() > 0) curHasTitle = true;
                }

                if (trimmed.indexOf("METADATA_KEY_TITLE=") >= 0
                        || trimmed.indexOf("android.media.metadata.TITLE=") >= 0) {
                    String t = parseStringField(trimmed, "METADATA_KEY_TITLE=");
                    if (t.length() == 0) {
                        t = parseStringField(trimmed, "android.media.metadata.TITLE=");
                    }
                    if (t.length() > 0) {
                        curTitle = t;
                        curHasTitle = true;
                    }
                }
                if (trimmed.indexOf("METADATA_KEY_ARTIST=") >= 0
                        || trimmed.indexOf("android.media.metadata.ARTIST=") >= 0) {
                    String a = parseStringField(trimmed, "METADATA_KEY_ARTIST=");
                    if (a.length() == 0) {
                        a = parseStringField(trimmed, "android.media.metadata.ARTIST=");
                    }
                    if (a.length() > 0) curArtist = a;
                }

                int durIdx = trimmed.indexOf("duration=");
                if (durIdx >= 0) {
                    long dur = parseLongField(trimmed, "duration=", false);
                    if (dur > 0L) curDur = dur;
                }
            }

            int score = sessionScore(curState, curHasTitle);
            if (score > bestScore) {
                bestScore = score;
                bestPkg = curPkg;
                bestTitle = curTitle;
                bestArtist = curArtist;
                bestPos = curPos;
                bestDur = curDur;
                bestState = curState;
                bestHasTitle = curHasTitle;
            }

            try {
                proc.destroy();
            } catch (Throwable ignored) {
            }
            p = null;

            if (bestScore > 0) {
                lastDumpTitle = bestTitle != null ? bestTitle : "";
                lastDumpArtist = bestArtist != null ? bestArtist : "";
                lastDumpPkg = bestPkg != null ? bestPkg : "";
                lastDumpPlaying = bestState == PlaybackState.STATE_PLAYING
                        || bestState == PlaybackState.STATE_BUFFERING;
                lastDumpPosMs = bestPos > 0L ? bestPos : 0L;
                lastDumpDurMs = bestDur > 0L ? bestDur : 0L;
            } else {
                lastDumpTitle = "";
                lastDumpArtist = "";
                lastDumpPkg = "";
                lastDumpPlaying = false;
                lastDumpPosMs = 0L;
                lastDumpDurMs = 0L;
            }
            lastDumpAtMs = dumpAt;
        } catch (Throwable ignored) {
        } finally {
            if (p != null) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
            }
            if (br != null) {
                try {
                    br.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
