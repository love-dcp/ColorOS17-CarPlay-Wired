package com.n.ocarhost.carui;

import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.media.AudioManager;
import android.net.Uri;
import android.provider.CallLog;
import android.provider.ContactsContract;
import android.telecom.TelecomManager;
import android.telephony.TelephonyManager;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

/** Phone data and call-control helper for the self-drawn CarPlay UI. */
public final class CarPlayPhoneManager {
    public static final int CALL_STATE_IDLE = 0;
    public static final int CALL_STATE_RINGING = 1;
    public static final int CALL_STATE_OFFHOOK = 2;

    private static volatile String lastCallerNumber = "";
    private static volatile String lastCallerName = "";

    private CarPlayPhoneManager() {
    }

    public static final class ContactItem {
        public final String name;
        public final String number;
        public final String initial;

        public ContactItem(String name, String number, String initial) {
            this.name = name == null ? "" : name;
            this.number = number == null ? "" : number;
            this.initial = initial == null ? "" : initial;
        }
    }

    public static final class CallLogItem {
        /** 1 = incoming, 2 = outgoing, 3 = missed. */
        public final int type;
        public final String name;
        public final String number;
        public final String timeText;

        public CallLogItem(int type, String name, String number, String timeText) {
            this.type = type;
            this.name = name == null ? "" : name;
            this.number = number == null ? "" : number;
            this.timeText = timeText == null ? "" : timeText;
        }
    }

    public static final class CallStatus {
        /** 0 = idle, 1 = ringing, 2 = offhook. */
        public final int state;
        public final String callerName;
        public final String callerNumber;

        public CallStatus(int state, String callerName, String callerNumber) {
            this.state = state;
            this.callerName = callerName == null ? "" : callerName;
            this.callerNumber = callerNumber == null ? "" : callerNumber;
        }
    }

    public static List<ContactItem> loadContacts(Context ctx) {
        List<ContactItem> result = new ArrayList<>();
        if (ctx == null) return result;
        Cursor cursor = null;
        try {
            String[] projection = {
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
            };
            String sortOrder = "starred DESC, times_contacted DESC, display_name ASC";
            cursor = ctx.getContentResolver().query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    projection, null, null, sortOrder);
            if (cursor == null) return result;
            int nameIdx = cursor.getColumnIndex(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME);
            int numberIdx = cursor.getColumnIndex(
                    ContactsContract.CommonDataKinds.Phone.NUMBER);
            HashSet<String> seen = new HashSet<>();
            while (cursor.moveToNext() && result.size() < 30) {
                String name = nameIdx >= 0 ? cursor.getString(nameIdx) : null;
                String number = numberIdx >= 0 ? cursor.getString(numberIdx) : null;
                if (number == null) number = "";
                number = number.trim();
                if (number.length() == 0) continue;
                String digits = digitsOnly(number);
                if (digits.length() == 0) continue;
                if (!seen.add(digits)) continue;
                if (name == null) name = "";
                name = name.trim();
                String initial = name.length() > 0
                        ? name.substring(0, 1).toUpperCase(Locale.getDefault()) : "#";
                result.add(new ContactItem(name, number, initial));
            }
        } catch (Throwable ignored) {
            return new ArrayList<>();
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return result;
    }

    public static List<CallLogItem> loadRecentCalls(Context ctx) {
        List<CallLogItem> result = new ArrayList<>();
        if (ctx == null) return result;
        Cursor cursor = null;
        try {
            String[] projection = {
                    CallLog.Calls.CACHED_NAME,
                    CallLog.Calls.NUMBER,
                    CallLog.Calls.TYPE,
                    CallLog.Calls.DATE
            };
            cursor = ctx.getContentResolver().query(
                    CallLog.Calls.CONTENT_URI, projection, null, null,
                    CallLog.Calls.DATE + " DESC");
            if (cursor == null) return result;
            int nameIdx = cursor.getColumnIndex(CallLog.Calls.CACHED_NAME);
            int numberIdx = cursor.getColumnIndex(CallLog.Calls.NUMBER);
            int typeIdx = cursor.getColumnIndex(CallLog.Calls.TYPE);
            int dateIdx = cursor.getColumnIndex(CallLog.Calls.DATE);
            while (cursor.moveToNext() && result.size() < 24) {
                String name = nameIdx >= 0 ? cursor.getString(nameIdx) : null;
                String number = numberIdx >= 0 ? cursor.getString(numberIdx) : null;
                int type = typeIdx >= 0 ? cursor.getInt(typeIdx) : 0;
                long date = dateIdx >= 0 ? cursor.getLong(dateIdx) : 0L;
                if (number == null) number = "";
                number = number.trim();
                if (name == null) name = "";
                name = name.trim();
                result.add(new CallLogItem(type, name, number, formatCallTime(date)));
            }
        } catch (Throwable ignored) {
            return new ArrayList<>();
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return result;
    }

    private static String formatCallTime(long millis) {
        try {
            if (millis <= 0L) return "";
            Calendar now = Calendar.getInstance();
            Calendar then = Calendar.getInstance();
            then.setTimeInMillis(millis);
            boolean sameDay = now.get(Calendar.YEAR) == then.get(Calendar.YEAR)
                    && now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR);
            if (sameDay) {
                return new SimpleDateFormat("HH:mm", Locale.getDefault())
                        .format(new Date(millis));
            }
            Calendar yesterday = (Calendar) now.clone();
            yesterday.add(Calendar.DAY_OF_YEAR, -1);
            boolean isYesterday = yesterday.get(Calendar.YEAR) == then.get(Calendar.YEAR)
                    && yesterday.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR);
            if (isYesterday) {
                return "昨天 " + new SimpleDateFormat("HH:mm", Locale.getDefault())
                        .format(new Date(millis));
            }
            return new SimpleDateFormat("M/d HH:mm", Locale.getDefault())
                    .format(new Date(millis));
        } catch (Throwable ignored) {
            return "";
        }
    }

    public static String lookupCallerName(Context ctx, String number) {
        if (number == null || number.trim().length() == 0) return "";
        String fallback = number.trim();
        if (ctx == null) return fallback;
        Cursor cursor = null;
        try {
            Uri uri = Uri.withAppendedPath(
                    ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                    Uri.encode(fallback));
            cursor = ctx.getContentResolver().query(
                    uri, new String[]{ContactsContract.PhoneLookup.DISPLAY_NAME},
                    null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                String name = cursor.getString(0);
                if (name != null && name.trim().length() > 0) return name.trim();
            }
        } catch (Throwable ignored) {
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return fallback;
    }

    public static CallStatus readCallStatus(Context ctx) {
        int state = CALL_STATE_IDLE;
        try {
            TelephonyManager tm = ctx == null ? null
                    : (TelephonyManager) ctx.getSystemService(Context.TELEPHONY_SERVICE);
            if (tm != null) {
                int raw = tm.getCallState();
                if (raw == TelephonyManager.CALL_STATE_RINGING) {
                    state = CALL_STATE_RINGING;
                } else if (raw == TelephonyManager.CALL_STATE_OFFHOOK) {
                    state = CALL_STATE_OFFHOOK;
                }
            }
        } catch (Throwable ignored) {
            state = CALL_STATE_IDLE;
        }
        String number = lastCallerNumber;
        String name = lastCallerName;
        return new CallStatus(state, name, number);
    }

    public static void updateFromIntent(Context ctx, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (action != null && !TelephonyManager.ACTION_PHONE_STATE_CHANGED.equals(action)) {
            return;
        }
        String state = null;
        String number = null;
        try {
            state = intent.getStringExtra(TelephonyManager.EXTRA_STATE);
            number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER);
        } catch (Throwable ignored) {
        }
        if (number != null && number.trim().length() > 0) {
            String trimmed = number.trim();
            lastCallerNumber = trimmed;
            lastCallerName = lookupCallerName(ctx, trimmed);
        }
        if (TelephonyManager.EXTRA_STATE_IDLE.equals(state)
                && (number == null || number.trim().length() == 0)) {
            lastCallerNumber = "";
            lastCallerName = "";
        }
    }

    public static boolean isMicMuted(Context ctx) {
        try {
            AudioManager am = ctx == null ? null
                    : (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            return am != null && am.isMicrophoneMute();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean toggleMicMute(Context ctx) {
        try {
            AudioManager am = ctx == null ? null
                    : (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return false;
            boolean next = !am.isMicrophoneMute();
            am.setMicrophoneMute(next);
            return next;
        } catch (Throwable ignored) {
            return isMicMuted(ctx);
        }
    }

    public static void answerCall(Context ctx) {
        try {
            TelecomManager tm = ctx == null ? null
                    : (TelecomManager) ctx.getSystemService(Context.TELECOM_SERVICE);
            if (tm != null) {
                tm.acceptRingingCall();
                return;
            }
        } catch (Throwable ignored) {
        }
        runRootKeyEvent("KEYCODE_CALL");
    }

    public static void endCall(Context ctx) {
        try {
            TelecomManager tm = ctx == null ? null
                    : (TelecomManager) ctx.getSystemService(Context.TELECOM_SERVICE);
            if (tm != null) {
                if (tm.endCall()) return;
            }
        } catch (Throwable ignored) {
        }
        runRootKeyEvent("KEYCODE_ENDCALL");
    }

    private static void runRootKeyEvent(String keyEvent) {
        Process p = null;
        BufferedReader br = null;
        try {
            ProcessBuilder pb;
            if (new java.io.File("/system/bin/su").exists()) {
                pb = new ProcessBuilder("/system/bin/su", "-c",
                        "input keyevent " + keyEvent);
            } else {
                pb = new ProcessBuilder("/system/bin/sh", "-c",
                        "input keyevent " + keyEvent);
            }
            pb.redirectErrorStream(true);
            p = pb.start();
            br = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"));
            while (br.readLine() != null) {
            }
            p.waitFor();
        } catch (Throwable ignored) {
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (Throwable ignored) {
                }
            }
            if (p != null) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String digitsOnly(String value) {
        if (value == null) return "";
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c >= '0' && c <= '9') sb.append(c);
        }
        return sb.toString();
    }
}
