package com.floatingtool.app;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * ১. "Set up a device" বাটনে ক্লিক করে (যদি থাকে),
 * ২. ফাইল থেকে নাম্বার বসায় ও "Next" বাটনে ক্লিক করে,
 * ৩. Next ক্লিক করার পর যদি পাসওয়ার্ড বা ডেট অফ বার্থ না চেয়ে "Forgot / ফরগেট" বাটন আসে,
 *    তাহলে অটোমেটিক Back চাপবে -> আগের নাম্বার মুছে পরের নতুন নাম্বার বসাবে -> আবার Next ক্লিক করবে,
 * ৪. ডেট অফ বার্থ / Birthday / Set date ডায়ালগ এলে মাস ও দিন ঠিক রেখে শুধু সাল স্ক্রল করে ২০০০ (2000) সেট করে SET চাপবে,
 * ৫. পাসওয়ার্ড ঘরে পপআপে সেভ করা পাসওয়ার্ড ক্লিক করে বসাবে ও Continue / Next চাপবে,
 * ৬. "Edit your Meta AI details" স্ক্রিন এলে "Confirm" বাটনে ক্লিক করবে,
 * ৭. সফল হলে নাম্বার ও পাসওয়ার্ড শিটে সেভ করবে এবং API থেকে OTP এনে OTP ঘরে বসাবে।
 */
public class AutoFillService extends AccessibilityService {

    public static final String PREFS = "tool_prefs";
    public static final String KEY_ON = "autofill_on";
    public static final String KEY_PREFIX = "strip_prefix";
    public static final String KEY_IDX = "num_idx";

    private static final int TARGET_YEAR = 2000;
    private static final long POLL_MAX_MS = 3 * 60 * 1000L;
    private static final long FILL_WINDOW_MS = 60 * 1000L;

    // "Send code / Try again" বাটনে ক্লিক: মোট ৪ বার, প্রতিবার ৩ সেকেন্ড পর
    private static final int RESEND_CLICKS = 4;
    private static final long RESEND_GAP_MS = 3000L;
    private static final long RESEND_FIRST_WAIT_MS = 60 * 1000L;
    private static final long RESEND_NEXT_WAIT_MS = 30 * 1000L;
    private static final int MAX_SKIP_RETRIES = 25;

    private final Handler h = new Handler(Looper.getMainLooper());
    private final AtomicInteger session = new AtomicInteger(0);
    private volatile String pendingOtp = null;
    private long otpAtMs = 0;
    private boolean scheduled = false;
    private long lastFillMs = 0;
    private volatile boolean busyFlow = false;

    private static final String[] SETUP_DEVICE_WORDS = {
            "set up a device", "setup a device", "set up device", "setup device"
    };
    private static final String[] NEXT_WORDS = {
            "next", "continue", "পরবর্তী", "এগিয়ে", "এগিয়ে"
    };
    private static final String[] CONFIRM_WORDS = {
            "confirm", "কনফার্ম", "নিশ্চিত"
    };
    private static final String[] SET_DATE_BTN_WORDS = {
            "set", "ok", "done", "সেট"
    };
    private static final String[] PHONE_WORDS = {
            "phone", "mobile", "msisdn", "number", "ফোন", "মোবাইল", "নম্বর", "নাম্বার", "নাম্বর"
    };
    private static final String[] PASSWORD_WORDS = {
            "password", "passcode", "পাসওয়ার্ড", "পাসওয়ার্ড", "পাস কোড"
    };
    private static final String[] DOB_WORDS = {
            "birth", "birthday", "date of birth", "dob", "set date", "জন্ম", "তারিখ", "বয়স", "বয়স"
    };
    private static final String[] FORGOT_WORDS = {
            "forgot", "forget", "ফরগেট", "ভুলে গেছেন", "ভুলে গেছ", "find your account", "recover"
    };
    private static final String[] OTP_WORDS = {
            "otp", "code", "verif", "pin", "sms", "কোড", "ওটিপি", "ভেরিফ"
    };
    private static final String[] RESEND_WORDS = {
            "try again", "send code", "resend", "send again", "send otp",
            "আবার", "পুনরায়", "পুনরায়", "কোড পাঠ", "রিসেন্ড"
    };
    private static final String[] NOT_PHONE_WORDS = {
            "card", "account", "nid", "password", "পাসওয়ার্ড", "পাসওয়ার্ড", "কার্ড"
    };

    // ---------- নাম্বার ফাইল ----------
    public static ArrayList<String> loadNumbers(Context c) {
        ArrayList<String> list = new ArrayList<>();
        try (InputStream in = c.openFileInput("numbers.txt");
             BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"))) {
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (!line.isEmpty()) list.add(line);
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    private SharedPreferences sp() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    private synchronized String nextNumber() {
        ArrayList<String> list = loadNumbers(this);
        int idx = sp().getInt(KEY_IDX, 0);
        if (idx >= list.size()) return null;
        sp().edit().putInt(KEY_IDX, idx + 1).apply();
        return list.get(idx);
    }

    // ---------- ইভেন্ট ----------
    @Override
    public void onAccessibilityEvent(AccessibilityEvent ev) {
        if (ev == null) return;
        CharSequence pkg = ev.getPackageName();
        if (pkg == null) return;
        String p = pkg.toString();
        if (p.equals(getPackageName()) || p.equals("com.android.systemui")) return;
        if (ev.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (sp().getBoolean("ready_for_fresh_cycle", false)) {
                sp().edit().putBoolean("ready_for_fresh_cycle", false)
                        .remove("two_fa_key").apply();
                busyFlow = false;
                lastFillMs = 0;
                pendingOtp = null;
            }
        }
        if (!sp().getBoolean(KEY_ON, true)) return;
        if (!scheduled) {
            scheduled = true;
            h.postDelayed(() -> {
                scheduled = false;
                process();
            }, 80);
        }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        Toast.makeText(this, "✔ অ্যাক্সেসিবিলিটি চালু হয়েছে", Toast.LENGTH_SHORT).show();
    }

    @Override
    public boolean onUnbind(Intent intent) {
        Toast.makeText(this, "✖ অ্যাক্সেসিবিলিটি বন্ধ হয়েছে", Toast.LENGTH_SHORT).show();
        return super.onUnbind(intent);
    }

    @Override
    public void onInterrupt() {
    }

    private void process() {
        try {
            if (!sp().getBoolean(KEY_ON, true)) return;
            if (pendingOtp != null && System.currentTimeMillis() - otpAtMs > FILL_WINDOW_MS) {
                endSession();
                return;
            }
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return;
            CharSequence rp = root.getPackageName();
            if (rp != null && rp.toString().equals(getPackageName())) return;

            // OTP এলে সাথে সাথে OTP ঘরে বসানো
            if (pendingOtp != null) {
                if (fillOtp(root)) {
                    String activeNum = sp().getString("last_active_number", "");
                    String twoFaKey = sp().getString("two_fa_key", "");
                    FloatingService.appendCreatedAccount(this, activeNum, twoFaKey);
                    Toast.makeText(this, "OTP বসানো হয়েছে — 2FA সেটআপ শুরু হচ্ছে ✔", Toast.LENGTH_SHORT).show();
                    pendingOtp = null;
                    final int fSid = session.incrementAndGet();
                    h.postDelayed(() -> runTwoFaPostOtpFlow(fSid, 0), 1200);
                }
                return;
            }

            if (busyFlow) return;
            if (System.currentTimeMillis() - lastFillMs < 3500) return;

            // "Edit your Meta AI details" স্ক্রিনে "Confirm" বাটন এলে ক্লিক করা
            AccessibilityNodeInfo confirmBtn = findConfirmButton(root, 0);
            if (confirmBtn != null) {
                busyFlow = true;
                lastFillMs = System.currentTimeMillis();
                if (tapNode(confirmBtn)) {
                    Toast.makeText(this, "Confirm ক্লিক করা হয়েছে ✔", Toast.LENGTH_SHORT).show();
                }
                h.postDelayed(() -> busyFlow = false, 1200);
                return;
            }

            // Birthday / Set date পিকার খোলা থাকলে ২০০০ সাল সেট করা
            if (hasYearWheelOrDatePicker(root)) {
                busyFlow = true;
                lastFillMs = System.currentTimeMillis();
                final int sid = session.incrementAndGet();
                setYear2000AndPasswordFlow(sid, "", "", 0);
                return;
            }

            // ১. স্ক্রিনে "Set up a device" বাটন থাকলে আগে সেটি ক্লিক করা
            AccessibilityNodeInfo setupBtn = findNodeByWords(root, SETUP_DEVICE_WORDS, 0);
            if (setupBtn != null) {
                busyFlow = true;
                lastFillMs = System.currentTimeMillis();
                final int sid = session.incrementAndGet();
                if (tapNode(setupBtn)) {
                    Toast.makeText(this, "Set up a device ক্লিক হয়েছে ✔", Toast.LENGTH_SHORT).show();
                    h.postDelayed(() -> afterSetupDevice(sid, 0), 700);
                } else {
                    busyFlow = false;
                }
                return;
            }

            // ২. নাম্বার ঘর খুঁজুন (খালি নাম্বার ঘর)
            AccessibilityNodeInfo phoneField = findPhoneInput(root, false);
            if (phoneField != null) {
                busyFlow = true;
                lastFillMs = System.currentTimeMillis();
                runNumberPasswordNextFlow(phoneField, false, 0);
            }
        } catch (Exception ignored) {
            busyFlow = false;
        }
    }

    private void afterSetupDevice(final int sid, final int attempt) {
        if (session.get() != sid) {
            busyFlow = false;
            return;
        }
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null) {
                AccessibilityNodeInfo phoneField = findPhoneInput(root, false);
                if (phoneField != null) {
                    runNumberPasswordNextFlow(phoneField, false, 0);
                    return;
                }
            }
        } catch (Exception ignored) {
        }
        if (attempt < 8) {
            h.postDelayed(() -> afterSetupDevice(sid, attempt + 1), 450);
        } else {
            busyFlow = false;
        }
    }

    // ---------- নাম্বার -> Next -> (ফরগেট হলে ব্যাক + নতুন নাম্বার) / DOB(2000) + পাসওয়ার্ড -> Continue ----------
    private void runNumberPasswordNextFlow(AccessibilityNodeInfo phoneField, boolean replaceExisting, final int skipCount) {
        if (skipCount >= MAX_SKIP_RETRIES) {
            Toast.makeText(this, "অনেকগুলো নাম্বারে ফরগেট এসেছে, থামানো হলো", Toast.LENGTH_LONG).show();
            busyFlow = false;
            return;
        }

        String raw = nextNumber();
        if (raw == null) {
            Toast.makeText(this, "ফাইলে আর নাম্বার নেই", Toast.LENGTH_LONG).show();
            busyFlow = false;
            return;
        }
        final String fullNumber = raw.replaceAll("[^0-9]", "");
        sp().edit().putString("last_active_number", fullNumber).apply();
        String showNumber = fullNumber;
        String strip = sp().getString(KEY_PREFIX, "").replaceAll("[^0-9]", "");
        if (!strip.isEmpty() && showNumber.startsWith(strip) && showNumber.length() > strip.length()) {
            showNumber = showNumber.substring(strip.length());
        }

        if (replaceExisting) {
            clearFieldText(phoneField);
        }

        boolean numOk = setText(phoneField, showNumber, true);
        if (!numOk) {
            busyFlow = false;
            return;
        }

        lastFillMs = System.currentTimeMillis();
        final String password = sp().getString("password", "");
        final String sheetUrl = "";
        final int sid = session.incrementAndGet();
        pendingOtp = null;

        // নাম্বার বসানোর পর Next বাটনে ক্লিক করে পরের স্ক্রিন চেক করবে
        h.postDelayed(() -> clickNextAndCheckScreen(sid, fullNumber, password, sheetUrl, skipCount, 0), 400);
    }

    private void clickNextAndCheckScreen(final int sid, final String fullNumber, final String password,
                                         final String sheetUrl, final int skipCount, final int attempt) {
        if (session.get() != sid) {
            busyFlow = false;
            return;
        }
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null) {
                if (hasPasswordOrDobInput(root) || hasOtpInput(root) || hasForgotScreen(root)) {
                    h.postDelayed(() -> inspectPostNextScreen(sid, fullNumber, password, sheetUrl, skipCount, 0), 450);
                    return;
                }
                AccessibilityNodeInfo nextBtn = findNextActionButton(root, 0);
                if (nextBtn != null && tapNode(nextBtn)) {
                    Toast.makeText(this, "Next ক্লিক করা হয়েছে ✔", Toast.LENGTH_SHORT).show();
                    h.postDelayed(() -> inspectPostNextScreen(sid, fullNumber, password, sheetUrl, skipCount, 0), 850);
                    return;
                }
            }
        } catch (Exception ignored) {
        }
        if (attempt < 8) {
            h.postDelayed(() -> clickNextAndCheckScreen(sid, fullNumber, password, sheetUrl, skipCount, attempt + 1), 400);
        } else {
            inspectPostNextScreen(sid, fullNumber, password, sheetUrl, skipCount, 0);
        }
    }

    private void inspectPostNextScreen(final int sid, final String fullNumber, final String password,
                                       final String sheetUrl, final int skipCount, final int pollAttempt) {
        if (session.get() != sid) {
            busyFlow = false;
            return;
        }
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null) {
                boolean hasPassOrDob = hasPasswordOrDobInput(root);
                boolean hasOtp = hasOtpInput(root);
                boolean hasForgot = hasForgotScreen(root);

                // ১) পাসওয়ার্ড বা ডেট অফ বার্থ চেয়েছে -> সফল নাম্বার!
                if (hasPassOrDob) {
                    if (!sheetUrl.isEmpty()) {
                        sendToSheetAsync(sheetUrl, fullNumber, password);
                    }

                    // যদি ইতিমধ্যে Set date / Year wheel খোলা থাকে
                    if (hasYearWheelOrDatePicker(root)) {
                        setYear2000AndPasswordFlow(sid, fullNumber, password, 0);
                        return;
                    }

                    // যদি Birthday বক্স দেখা যায় (যেমন Birthday (0 years old) / December 1, 2026)
                    AccessibilityNodeInfo bdayField = findBirthdayPickerTrigger(root);
                    if (bdayField != null) {
                        tapNode(bdayField);
                        Toast.makeText(this, "Birthday খোলা হচ্ছে...", Toast.LENGTH_SHORT).show();
                        h.postDelayed(() -> setYear2000AndPasswordFlow(sid, fullNumber, password, 0), 500);
                        return;
                    }

                    // সরাসরি পাসওয়ার্ড ঘর থাকলে পাসওয়ার্ড বসাবে
                    AccessibilityNodeInfo passField = findPasswordInput(root);
                    if (passField != null && !password.isEmpty()) {
                        if (setText(passField, password, true)) {
                            Toast.makeText(this, "পাসওয়ার্ড বসানো হয়েছে ✔", Toast.LENGTH_SHORT).show();
                        }
                        h.postDelayed(() -> clickFinalNextAndStartOtp(sid, fullNumber, 0), 450);
                    } else {
                        startOtpAndResendSession(sid, fullNumber);
                    }
                    return;
                }

                // ২) পাসওয়ার্ড বা ডেট অফ বার্থ না চেয়ে "ফরগেট / Forgot" বাটন এসেছে -> অটো ব্যাক করে নাম্বার পরিবর্তন
                if (hasForgot && !hasOtp) {
                    Toast.makeText(this, "ফরগেট এসেছে — ব্যাক করে পরের নাম্বার বসানো হচ্ছে ↺", Toast.LENGTH_SHORT).show();
                    performBackAndRetryNextNumber(sid, skipCount + 1, 0);
                    return;
                }

                // ৩) সরাসরি OTP ঘর চলে এলে
                if (hasOtp) {
                    if (!sheetUrl.isEmpty()) {
                        sendToSheetAsync(sheetUrl, fullNumber, password);
                    }
                    startOtpAndResendSession(sid, fullNumber);
                    return;
                }
            }
        } catch (Exception ignored) {
        }

        if (pollAttempt < 6) {
            h.postDelayed(() -> inspectPostNextScreen(sid, fullNumber, password, sheetUrl, skipCount, pollAttempt + 1), 500);
        } else {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null && hasForgotScreen(root)) {
                Toast.makeText(this, "ফরগেট এসেছে — ব্যাক করে পরের নাম্বার বসানো হচ্ছে ↺", Toast.LENGTH_SHORT).show();
                performBackAndRetryNextNumber(sid, skipCount + 1, 0);
            } else {
                startOtpAndResendSession(sid, fullNumber);
            }
        }
    }

    /**
     * Set date / Birthday পিকারে মাস ও দিন ঠিক রেখে নিচের দিকে স্ক্রল করে সাল ২০০০ (2000) সেট করে,
     * SET বাটনে ক্লিক করে এবং নিচের পাসওয়ার্ড ঘরে পাসওয়ার্ড বসায়।
     */
    private void setYear2000AndPasswordFlow(final int sid, final String fullNumber, final String password, final int step) {
        if (session.get() != sid) {
            busyFlow = false;
            return;
        }
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null) {
                AccessibilityNodeInfo yearWheel = findYearWheelNode(root);
                if (yearWheel != null) {
                    int currentYear = extractYearFromNode(yearWheel);
                    if (currentYear > 0 && currentYear != TARGET_YEAR && step < 65) {
                        // ২০০০ সাল না পাওয়া পর্যন্ত ওপরের দিকে স্ক্রল করবে (কন্টেন্ট ওপরের দিকে সরাতে নিচ থেকে ওপরে সোয়াইপ)
                        boolean scrolled = scrollWheelToTopDirection(yearWheel, currentYear > TARGET_YEAR);
                        int nextDelay = scrolled ? 110 : 170;
                        h.postDelayed(() -> setYear2000AndPasswordFlow(sid, fullNumber, password, step + 1), nextDelay);
                        return;
                    }
                    // ২০০০ সালে পৌঁছালে SET বাটনে ক্লিক করে পাসওয়ার্ড ও Continue চাপবে
                    AccessibilityNodeInfo setBtn = findSetDateButton(root, 0);
                    if (setBtn != null) {
                        tapNode(setBtn);
                        Toast.makeText(this, "2000 সাল সেট করা হয়েছে ✔", Toast.LENGTH_SHORT).show();
                        h.postDelayed(() -> fillPasswordAndClickContinue(sid, fullNumber, password, 0), 500);
                        return;
                    }
                }
            }
        } catch (Exception ignored) {
        }

        if (step < 12) {
            h.postDelayed(() -> setYear2000AndPasswordFlow(sid, fullNumber, password, step + 1), 350);
        } else {
            fillPasswordAndClickContinue(sid, fullNumber, password, 0);
        }
    }

    private boolean scrollWheelToTopDirection(AccessibilityNodeInfo wheel, boolean goToSmallerYear) {
        if (wheel == null) return false;
        if (goToSmallerYear) {
            if (wheel.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) return true;
        } else {
            if (wheel.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) return true;
        }
        Rect r = new Rect();
        wheel.getBoundsInScreen(r);
        if (!r.isEmpty() && Build.VERSION.SDK_INT >= 24) {
            float cx = r.exactCenterX();
            // ওপরের দিকের আইটেমগুলো (যেমন ২০০০) নিচে নামিয়ে আনতে ওপর থেকে নিচে সোয়াইপ করে
            float startY = r.top + r.height() * 0.25f;
            float endY = r.top + r.height() * 0.75f;
            Path p = new Path();
            p.moveTo(cx, startY);
            p.lineTo(cx, endY);
            GestureDescription.StrokeDescription s = new GestureDescription.StrokeDescription(p, 0, 140);
            GestureDescription.Builder gb = new GestureDescription.Builder();
            gb.addStroke(s);
            return dispatchGesture(gb.build(), null, null);
        }
        return false;
    }

    private void fillPasswordAndClickContinue(final int sid, final String fullNumber, final String password, final int attempt) {
        if (session.get() != sid) {
            busyFlow = false;
            return;
        }
        String pwd = password.isEmpty() ? sp().getString("password", "") : password;
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null) {
                AccessibilityNodeInfo passField = findPasswordInput(root);
                if (passField != null) {
                    if (!pwd.isEmpty() && setText(passField, pwd, true)) {
                        Toast.makeText(this, "পাসওয়ার্ড বসানো হয়েছে ✔", Toast.LENGTH_SHORT).show();
                    }
                    h.postDelayed(() -> clickFinalNextAndStartOtp(sid, fullNumber, 0), 450);
                    return;
                }
            }
        } catch (Exception ignored) {
        }
        if (attempt < 6) {
            h.postDelayed(() -> fillPasswordAndClickContinue(sid, fullNumber, pwd, attempt + 1), 350);
        } else {
            clickFinalNextAndStartOtp(sid, fullNumber, 0);
        }
    }

    private void fillPasswordAfterDate(final int sid, final String fullNumber, final String password, final int attempt) {
        if (session.get() != sid) {
            busyFlow = false;
            return;
        }
        String pwd = password.isEmpty() ? sp().getString("password", "") : password;
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null && !pwd.isEmpty()) {
                AccessibilityNodeInfo passField = findPasswordInput(root);
                if (passField != null) {
                    if (setText(passField, pwd, true)) {
                        Toast.makeText(this, "পাসওয়ার্ড বসানো হয়েছে ✔", Toast.LENGTH_SHORT).show();
                    }
                    h.postDelayed(() -> clickFinalNextAndStartOtp(sid, fullNumber, 0), 450);
                    return;
                }
            }
        } catch (Exception ignored) {
        }
        if (attempt < 6) {
            h.postDelayed(() -> fillPasswordAfterDate(sid, fullNumber, pwd, attempt + 1), 350);
        } else {
            clickFinalNextAndStartOtp(sid, fullNumber, 0);
        }
    }

    private boolean scrollWheelDown(AccessibilityNodeInfo wheel) {
        if (wheel == null) return false;
        if (wheel.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) return true;
        Rect r = new Rect();
        wheel.getBoundsInScreen(r);
        if (!r.isEmpty() && Build.VERSION.SDK_INT >= 24) {
            float cx = r.exactCenterX();
            float startY = r.top + r.height() * 0.75f;
            float endY = r.top + r.height() * 0.25f;
            Path p = new Path();
            p.moveTo(cx, startY);
            p.lineTo(cx, endY);
            GestureDescription.StrokeDescription s = new GestureDescription.StrokeDescription(p, 0, 140);
            GestureDescription.Builder gb = new GestureDescription.Builder();
            gb.addStroke(s);
            return dispatchGesture(gb.build(), null, null);
        }
        return false;
    }

    private boolean scrollWheelUp(AccessibilityNodeInfo wheel) {
        if (wheel == null) return false;
        if (wheel.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) return true;
        Rect r = new Rect();
        wheel.getBoundsInScreen(r);
        if (!r.isEmpty() && Build.VERSION.SDK_INT >= 24) {
            float cx = r.exactCenterX();
            float startY = r.top + r.height() * 0.25f;
            float endY = r.top + r.height() * 0.75f;
            Path p = new Path();
            p.moveTo(cx, startY);
            p.lineTo(cx, endY);
            GestureDescription.StrokeDescription s = new GestureDescription.StrokeDescription(p, 0, 140);
            GestureDescription.Builder gb = new GestureDescription.Builder();
            gb.addStroke(s);
            return dispatchGesture(gb.build(), null, null);
        }
        return false;
    }

    private int extractYearFromNode(AccessibilityNodeInfo n) {
        if (n == null) return -1;
        StringBuilder sb = new StringBuilder();
        if (n.getText() != null) sb.append(n.getText()).append(' ');
        if (n.getContentDescription() != null) sb.append(n.getContentDescription()).append(' ');
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo ch = n.getChild(i);
            if (ch != null) {
                if (ch.getText() != null) sb.append(ch.getText()).append(' ');
                if (ch.getContentDescription() != null) sb.append(ch.getContentDescription()).append(' ');
            }
        }
        String digits = sb.toString().replaceAll("[^0-9]", " ").trim();
        for (String tok : digits.split("\\s+")) {
            if (tok.length() == 4) {
                try {
                    int y = Integer.parseInt(tok);
                    if (y >= 1900 && y <= 2100) return y;
                } catch (Exception ignored) {
                }
            }
        }
        return -1;
    }

    private AccessibilityNodeInfo findYearWheelNode(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> wheels = new ArrayList<>();
        collectYearWheels(root, wheels, 0);
        if (wheels.isEmpty()) return null;
        // সাধারণত ডানদিকের (সবচেয়ে বেশি X কোঅর্ডিনেটের) হুইলটি সাল (Year) হয়
        AccessibilityNodeInfo best = wheels.get(0);
        Rect bestR = new Rect();
        best.getBoundsInScreen(bestR);
        for (int i = 1; i < wheels.size(); i++) {
            AccessibilityNodeInfo cand = wheels.get(i);
            Rect cr = new Rect();
            cand.getBoundsInScreen(cr);
            if (cr.centerX() > bestR.centerX()) {
                best = cand;
                bestR = cr;
            }
        }
        return best;
    }

    private void collectYearWheels(AccessibilityNodeInfo node, List<AccessibilityNodeInfo> out, int depth) {
        if (node == null || depth > 30) return;
        int y = extractYearFromNode(node);
        if (y >= 1900 && y <= 2100 && node.isVisibleToUser()) {
            out.add(node);
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            collectYearWheels(node.getChild(i), out, depth + 1);
        }
    }

    private boolean hasYearWheelOrDatePicker(AccessibilityNodeInfo root) {
        if (findYearWheelNode(root) != null) return true;
        return containsVisibleWords(root, new String[]{"set date"}, 0);
    }

    private AccessibilityNodeInfo findBirthdayPickerTrigger(AccessibilityNodeInfo root) {
        return findClickableOrNodeByWords(root, new String[]{"birthday", "date of birth", "জন্ম"}, 0);
    }

    private AccessibilityNodeInfo findSetDateButton(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 30) return null;
        if (node.isVisibleToUser() && !node.isEditable()) {
            String t = ((node.getText() == null ? "" : node.getText().toString()) + " "
                    + (node.getContentDescription() == null ? "" : node.getContentDescription().toString()))
                    .toLowerCase().trim();
            if (!t.isEmpty()) {
                for (String w : SET_DATE_BTN_WORDS) {
                    if (t.equals(w) || t.startsWith(w + " ")) return node;
                }
            }
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo r = findSetDateButton(node.getChild(i), depth + 1);
            if (r != null) return r;
        }
        return null;
    }

    private AccessibilityNodeInfo findConfirmButton(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 30) return null;
        if (node.isVisibleToUser() && !node.isEditable()) {
            String t = ((node.getText() == null ? "" : node.getText().toString()) + " "
                    + (node.getContentDescription() == null ? "" : node.getContentDescription().toString()))
                    .toLowerCase().trim();
            if (!t.isEmpty() && hasAny(t, CONFIRM_WORDS)) return node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo r = findConfirmButton(node.getChild(i), depth + 1);
            if (r != null) return r;
        }
        return null;
    }

    private AccessibilityNodeInfo findClickableOrNodeByWords(AccessibilityNodeInfo node, String[] words, int depth) {
        if (node == null || depth > 30) return null;
        if (node.isVisibleToUser()) {
            String t = ((node.getText() == null ? "" : node.getText().toString()) + " "
                    + (node.getContentDescription() == null ? "" : node.getContentDescription().toString()))
                    .toLowerCase().trim();
            if (!t.isEmpty() && hasAny(t, words)) return node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo r = findClickableOrNodeByWords(node.getChild(i), words, depth + 1);
            if (r != null) return r;
        }
        return null;
    }

    /** অটোমেটিক ব্যাক চাপবে, নাম্বার ঘরে ফিরে এলে পুরোনো নাম্বার বদলে নতুন নাম্বার বসিয়ে আবার Next চাপবে */
    private void performBackAndRetryNextNumber(final int sid, final int nextSkipCount, final int stepAttempt) {
        if (session.get() != sid) {
            busyFlow = false;
            return;
        }
        if (stepAttempt == 0) {
            performGlobalAction(GLOBAL_ACTION_BACK);
            h.postDelayed(() -> performBackAndRetryNextNumber(sid, nextSkipCount, 1), 850);
            return;
        }

        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null) {
                AccessibilityNodeInfo phoneField = findPhoneInput(root, true);
                if (phoneField != null) {
                    runNumberPasswordNextFlow(phoneField, true, nextSkipCount);
                    return;
                }
                if (stepAttempt == 3 && hasForgotScreen(root)) {
                    performGlobalAction(GLOBAL_ACTION_BACK);
                }
            }
        } catch (Exception ignored) {
        }

        if (stepAttempt < 8) {
            h.postDelayed(() -> performBackAndRetryNextNumber(sid, nextSkipCount, stepAttempt + 1), 500);
        } else {
            busyFlow = false;
        }
    }

    private void clickFinalNextAndStartOtp(final int sid, final String fullNumber, final int attempt) {
        if (session.get() != sid) {
            busyFlow = false;
            return;
        }
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null) {
                if (hasOtpInput(root)) {
                    startOtpAndResendSession(sid, fullNumber);
                    return;
                }
                AccessibilityNodeInfo nextBtn = findNextActionButton(root, 0);
                if (nextBtn != null && tapNode(nextBtn)) {
                    Toast.makeText(this, "Next / Continue ক্লিক করা হয়েছে ✔", Toast.LENGTH_SHORT).show();
                    h.postDelayed(() -> startOtpAndResendSession(sid, fullNumber), 500);
                    return;
                }
            }
        } catch (Exception ignored) {
        }
        if (attempt < 6) {
            h.postDelayed(() -> clickFinalNextAndStartOtp(sid, fullNumber, attempt + 1), 400);
        } else {
            startOtpAndResendSession(sid, fullNumber);
        }
    }

    private void startOtpAndResendSession(final int sid, final String number) {
        if (session.get() != sid) {
            busyFlow = false;
            return;
        }
        final String api = MainActivity.getSavedApi(this);
        if (api.isEmpty()) {
            busyFlow = false;
            Toast.makeText(this, "API সেভ করা নেই — অ্যাপে গিয়ে API সেভ করুন", Toast.LENGTH_LONG).show();
            return;
        }
        final long after = System.currentTimeMillis() / 1000 - 60;
        h.postDelayed(() -> clickStep(sid, number, api, after, 0,
                System.currentTimeMillis() + RESEND_FIRST_WAIT_MS), 400);
    }

    // ---------- শিট/URL-এ নাম্বার ও পাসওয়ার্ড পাঠানো ----------
    private void sendToSheetAsync(final String sheetUrl, final String number, final String password) {
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                String sep = sheetUrl.contains("?") ? "&" : "?";
                String fullUrl = sheetUrl + sep
                        + "number=" + URLEncoder.encode(number, "UTF-8")
                        + "&password=" + URLEncoder.encode(password, "UTF-8");

                URL u = new URL(fullUrl);
                conn = (HttpURLConnection) u.openConnection();
                conn.setInstanceFollowRedirects(true);
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(10000);
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");

                String body = "number=" + URLEncoder.encode(number, "UTF-8")
                        + "&password=" + URLEncoder.encode(password, "UTF-8");
                byte[] outBytes = body.getBytes("UTF-8");
                conn.setFixedLengthStreamingMode(outBytes.length);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(outBytes);
                }
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    conn.disconnect();
                    URL gu = new URL(fullUrl);
                    conn = (HttpURLConnection) gu.openConnection();
                    conn.setInstanceFollowRedirects(true);
                    conn.setConnectTimeout(10000);
                    conn.setReadTimeout(10000);
                    conn.setRequestMethod("GET");
                    conn.getResponseCode();
                }
            } catch (Exception ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }
        }).start();
    }

    // ---------- স্ক্রিন শনাক্তকরণ ----------
    private boolean hasPasswordOrDobInput(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> edits = new ArrayList<>();
        collectEditable(root, edits, 0);
        for (AccessibilityNodeInfo n : edits) {
            if (isPasswordField(n)) return true;
            String s = meta(n);
            if (hasAny(s, DOB_WORDS)) return true;
        }
        return containsVisibleWords(root, DOB_WORDS, 0);
    }

    private boolean hasForgotScreen(AccessibilityNodeInfo root) {
        return containsVisibleWords(root, FORGOT_WORDS, 0);
    }

    private boolean containsVisibleWords(AccessibilityNodeInfo node, String[] words, int depth) {
        if (node == null || depth > 30) return false;
        if (node.isVisibleToUser()) {
            String t = ((node.getText() == null ? "" : node.getText().toString()) + " "
                    + (node.getContentDescription() == null ? "" : node.getContentDescription().toString()))
                    .toLowerCase().trim();
            if (!t.isEmpty() && hasAny(t, words)) return true;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (containsVisibleWords(node.getChild(i), words, depth + 1)) return true;
        }
        return false;
    }

    // ---------- রিসেন্ড ও OTP পোলিং ----------
    private boolean hasOtpInput(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> edits = new ArrayList<>();
        collectEditable(root, edits, 0);
        int boxes = 0;
        for (AccessibilityNodeInfo n : edits) {
            if (maxLen(n) == 1) boxes++;
            else {
                String s = meta(n);
                int cls = n.getInputType() & InputType.TYPE_MASK_CLASS;
                int ml = maxLen(n);
                if (hasAny(s, OTP_WORDS)
                        || (cls == InputType.TYPE_CLASS_NUMBER && ml >= 4 && ml <= 8)) return true;
            }
        }
        return boxes >= 4 && boxes <= 8;
    }

    private AccessibilityNodeInfo findResendButton(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 30) return null;
        if (node.isVisibleToUser() && !node.isEditable()) {
            String t = ((node.getText() == null ? "" : node.getText().toString()) + " "
                    + (node.getContentDescription() == null ? "" : node.getContentDescription().toString()))
                    .toLowerCase();
            if (!t.trim().isEmpty() && hasAny(t, RESEND_WORDS)) return node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo r = findResendButton(node.getChild(i), depth + 1);
            if (r != null) return r;
        }
        return null;
    }

    private void clickStep(final int id, final String number, final String api, final long after,
                           final int done, final long deadline) {
        if (session.get() != id) return;
        if (done >= RESEND_CLICKS) {
            busyFlow = false;
            beginPolling(id, number, api, after);
            return;
        }
        boolean clicked = false;
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null && hasOtpInput(root)) {
                AccessibilityNodeInfo btn = findResendButton(root, 0);
                if (btn != null && tapNode(btn)) clicked = true;
            }
        } catch (Exception ignored) {
        }
        if (clicked) {
            final int n = done + 1;
            Toast.makeText(this, "রিসেন্ড ক্লিক " + n + "/" + RESEND_CLICKS, Toast.LENGTH_SHORT).show();
            h.postDelayed(() -> clickStep(id, number, api, after, n,
                    System.currentTimeMillis() + RESEND_NEXT_WAIT_MS), RESEND_GAP_MS);
        } else if (System.currentTimeMillis() < deadline) {
            h.postDelayed(() -> clickStep(id, number, api, after, done, deadline), 300);
        } else {
            busyFlow = false;
            beginPolling(id, number, api, after);
        }
    }

    private void beginPolling(final int id, final String number, final String api, final long after) {
        new Thread(() -> {
            long end = System.currentTimeMillis() + POLL_MAX_MS;
            while (session.get() == id && System.currentTimeMillis() < end) {
                String otp = fetchOtp(api, number, after);
                if (otp != null) {
                    if (session.get() == id) {
                        final String o = otp;
                        h.post(() -> {
                            pendingOtp = o;
                            otpAtMs = System.currentTimeMillis();
                            clickOtpBoxAndFill(id, 0);
                        });
                    }
                    return;
                }
                try {
                    Thread.sleep(1200);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }).start();
    }

    private void clickOtpBoxAndFill(final int id, final int attempt) {
        if (session.get() != id || pendingOtp == null) return;
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null) {
                if (fillOtp(root)) {
                    String activeNum = sp().getString("last_active_number", "");
                    String twoFaKey = sp().getString("two_fa_key", "");
                    FloatingService.appendCreatedAccount(this, activeNum, twoFaKey);
                    Toast.makeText(this, "OTP বসানো হয়েছে — 2FA সেটআপ শুরু হচ্ছে ✔", Toast.LENGTH_SHORT).show();
                    pendingOtp = null;
                    final int fSid = session.incrementAndGet();
                    h.postDelayed(() -> runTwoFaPostOtpFlow(fSid, 0), 1200);
                    return;
                }
            }
        } catch (Exception ignored) {
        }
        if (attempt < 25) {
            h.postDelayed(() -> clickOtpBoxAndFill(id, attempt + 1), 300);
        }
    }

    private void retryTick() {
        if (pendingOtp == null) return;
        process();
        if (pendingOtp != null) h.postDelayed(this::retryTick, 300);
    }

    private void endSession() {
        busyFlow = false;
        session.incrementAndGet();
        pendingOtp = null;
    }

    private String fetchOtp(String api, String number, long after) {
        HttpURLConnection c = null;
        try {
            String u = api + (api.contains("?") ? "&" : "?")
                    + "number=" + number + "&after=" + after + "&limit=1";
            c = (HttpURLConnection) new URL(u).openConnection();
            c.setConnectTimeout(10000);
            c.setReadTimeout(10000);
            c.setRequestMethod("GET");
            if (c.getResponseCode() != 200) return null;
            BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null && sb.length() < 20000) sb.append(line);
            br.close();
            JSONObject j = new JSONObject(sb.toString());
            if (!"success".equals(j.optString("status"))) return null;
            JSONArray arr = j.optJSONArray("otps");
            if (arr == null || arr.length() == 0) return null;
            String otp = arr.getJSONObject(0).optString("otp", "").replaceAll("[^0-9A-Za-z]", "");
            return otp.isEmpty() ? null : otp;
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    // ---------- OTP বসানো ----------
    private boolean fillOtp(AccessibilityNodeInfo root) {
        String otp = pendingOtp;
        if (otp == null) return false;
        List<AccessibilityNodeInfo> edits = new ArrayList<>();
        collectEditable(root, edits, 0);
        if (edits.isEmpty()) return false;

        List<AccessibilityNodeInfo> boxes = new ArrayList<>();
        for (AccessibilityNodeInfo n : edits) if (maxLen(n) == 1) boxes.add(n);
        if (boxes.size() >= 4 && boxes.size() <= 8) {
            int cnt = Math.min(boxes.size(), otp.length());
            boolean any = false;
            for (int i = 0; i < cnt; i++) {
                AccessibilityNodeInfo box = boxes.get(i);
                tapNode(box);
                box.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                any |= setText(box, otp.substring(i, i + 1), true);
            }
            return any;
        }

        AccessibilityNodeInfo target = null;
        for (AccessibilityNodeInfo n : edits) {
            if (isOtpField(n)) {
                target = n;
                break;
            }
        }
        if (target == null) {
            AccessibilityNodeInfo f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (f != null && f.isEditable() && !isPhoneField(f) && !f.isPassword()) target = f;
        }
        if (target == null) {
            for (AccessibilityNodeInfo n : edits) {
                if (!isPhoneField(n) && !n.isPassword()) {
                    target = n;
                    break;
                }
            }
        }
        if (target == null) return false;

        // আগে ওটিপি ঘরের মধ্যে ক্লিক ও ফোকাস করে তারপর ওটিপি বসাবে
        tapNode(target);
        target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
        return setText(target, otp, true);
    }

    // ---------- সাহায্যকারী ----------
    private AccessibilityNodeInfo findPhoneInput(AccessibilityNodeInfo root, boolean allowFilled) {
        AccessibilityNodeInfo f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (f != null && f.isEditable() && (allowFilled || isEmptyField(f)) && isPhoneField(f)) return f;
        List<AccessibilityNodeInfo> edits = new ArrayList<>();
        collectEditable(root, edits, 0);
        for (AccessibilityNodeInfo n : edits) {
            if ((allowFilled || isEmptyField(n)) && isPhoneField(n)) return n;
        }
        return null;
    }

    private AccessibilityNodeInfo findPasswordInput(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> edits = new ArrayList<>();
        collectEditable(root, edits, 0);
        for (AccessibilityNodeInfo n : edits) {
            if (isEmptyField(n) && isPasswordField(n)) return n;
        }
        return null;
    }

    private boolean isPasswordField(AccessibilityNodeInfo n) {
        if (n.isPassword()) return true;
        String s = meta(n);
        if (hasAny(s, OTP_WORDS)) return false;
        if (hasAny(s, PASSWORD_WORDS)) return true;
        int variation = n.getInputType() & InputType.TYPE_MASK_VARIATION;
        return variation == InputType.TYPE_TEXT_VARIATION_PASSWORD
                || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
                || variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD;
    }

    private AccessibilityNodeInfo findNodeByWords(AccessibilityNodeInfo node, String[] words, int depth) {
        if (node == null || depth > 30) return null;
        if (node.isVisibleToUser() && !node.isEditable()) {
            String t = ((node.getText() == null ? "" : node.getText().toString()) + " "
                    + (node.getContentDescription() == null ? "" : node.getContentDescription().toString()))
                    .toLowerCase().trim();
            if (!t.isEmpty() && hasAny(t, words)) return node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo r = findNodeByWords(node.getChild(i), words, depth + 1);
            if (r != null) return r;
        }
        return null;
    }

    private AccessibilityNodeInfo findNextActionButton(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 30) return null;
        if (node.isVisibleToUser() && !node.isEditable()) {
            String t = ((node.getText() == null ? "" : node.getText().toString()) + " "
                    + (node.getContentDescription() == null ? "" : node.getContentDescription().toString()))
                    .toLowerCase().trim();
            if (!t.isEmpty() && !hasAny(t, RESEND_WORDS) && hasAny(t, NEXT_WORDS)) return node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo r = findNextActionButton(node.getChild(i), depth + 1);
            if (r != null) return r;
        }
        return null;
    }

    private boolean clickNode(AccessibilityNodeInfo n) {
        AccessibilityNodeInfo cur = n;
        for (int i = 0; i < 6 && cur != null; i++) {
            if (cur.isEnabled() && cur.isClickable()
                    && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
            cur = cur.getParent();
        }
        return false;
    }

    private boolean tapNode(AccessibilityNodeInfo n) {
        if (clickNode(n)) return true;
        if (Build.VERSION.SDK_INT >= 24) {
            Rect rect = new Rect();
            n.getBoundsInScreen(rect);
            if (!rect.isEmpty()) {
                float cx = rect.exactCenterX();
                float cy = rect.exactCenterY();
                Path path = new Path();
                path.moveTo(cx, cy);
                GestureDescription.StrokeDescription stroke =
                        new GestureDescription.StrokeDescription(path, 0, 60);
                GestureDescription.Builder gb = new GestureDescription.Builder();
                gb.addStroke(stroke);
                return dispatchGesture(gb.build(), null, null);
            }
        }
        return false;
    }

    private void collectEditable(AccessibilityNodeInfo node, List<AccessibilityNodeInfo> out, int depth) {
        if (node == null || depth > 30) return;
        if (node.isEditable() && node.isVisibleToUser()) out.add(node);
        for (int i = 0; i < node.getChildCount(); i++) {
            collectEditable(node.getChild(i), out, depth + 1);
        }
    }

    private void clearFieldText(AccessibilityNodeInfo n) {
        tapNode(n);
        n.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
        Bundle b = new Bundle();
        b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "");
        n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
    }

    private boolean setText(AccessibilityNodeInfo n, String text, boolean focusFirst) {
        if (focusFirst) {
            tapNode(n);
            n.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
        }
        Bundle b = new Bundle();
        b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        if (n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)) return true;
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("t", text));
            n.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            return n.performAction(AccessibilityNodeInfo.ACTION_PASTE);
        } catch (Exception e) {
            return false;
        }
    }

    private int maxLen(AccessibilityNodeInfo n) {
        return n.getMaxTextLength();
    }

    private boolean isEmptyField(AccessibilityNodeInfo n) {
        CharSequence t = n.getText();
        if (t == null || t.length() == 0) return true;
        return Build.VERSION.SDK_INT >= 26 && n.isShowingHintText();
    }

    private String meta(AccessibilityNodeInfo n) {
        StringBuilder sb = new StringBuilder();
        if (Build.VERSION.SDK_INT >= 26 && n.getHintText() != null) sb.append(n.getHintText()).append(' ');
        if (n.getText() != null && !(Build.VERSION.SDK_INT >= 26 && n.isShowingHintText())) sb.append(n.getText()).append(' ');
        if (n.getContentDescription() != null) sb.append(n.getContentDescription()).append(' ');
        if (n.getViewIdResourceName() != null) sb.append(n.getViewIdResourceName());
        return sb.toString().toLowerCase();
    }

    private boolean hasAny(String s, String[] words) {
        for (String w : words) if (s.contains(w)) return true;
        return false;
    }

    private boolean isPhoneField(AccessibilityNodeInfo n) {
        if (n.isPassword()) return false;
        String s = meta(n);
        if (hasAny(s, OTP_WORDS) || hasAny(s, NOT_PHONE_WORDS)) return false;
        int cls = n.getInputType() & InputType.TYPE_MASK_CLASS;
        if (cls == InputType.TYPE_CLASS_PHONE) return true;
        return hasAny(s, PHONE_WORDS);
    }

    private boolean isOtpField(AccessibilityNodeInfo n) {
        if (n.isPassword() && !hasAny(meta(n), OTP_WORDS)) return false;
        if (!isEmptyField(n)) return false;
        String s = meta(n);
        if (hasAny(s, OTP_WORDS)) return true;
        int cls = n.getInputType() & InputType.TYPE_MASK_CLASS;
        int ml = maxLen(n);
        return cls == InputType.TYPE_CLASS_NUMBER && ml >= 4 && ml <= 8;
    }

    // ---------- TOTP (2FA 6-digit code) Generator ----------
    private static String generateTotp6(String secretRaw) {
        try {
            String b32 = secretRaw == null ? "" : secretRaw.replaceAll("[^A-Za-z2-7]", "").toUpperCase();
            if (b32.length() < 8) return "";
            byte[] key = decodeBase32(b32);
            if (key == null || key.length == 0) return "";
            long counter = (System.currentTimeMillis() / 1000L) / 30L;
            byte[] msg = new byte[8];
            for (int i = 7; i >= 0; i--) {
                msg[i] = (byte) (counter & 0xFFL);
                counter >>= 8;
            }
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA1");
            mac.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA1"));
            byte[] hash = mac.doFinal(msg);
            int offset = hash[hash.length - 1] & 0x0F;
            int binary = ((hash[offset] & 0x7F) << 24)
                    | ((hash[offset + 1] & 0xFF) << 16)
                    | ((hash[offset + 2] & 0xFF) << 8)
                    | (hash[offset + 3] & 0xFF);
            int otp = binary % 1000000;
            return String.format(java.util.Locale.US, "%06d", otp);
        } catch (Exception e) {
            return "";
        }
    }

    private static byte[] decodeBase32(String s) {
        final String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        int buffer = 0, bitsLeft = 0;
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i++) {
            int val = alphabet.indexOf(s.charAt(i));
            if (val < 0) continue;
            buffer = (buffer << 5) | val;
            bitsLeft += 5;
            if (bitsLeft >= 8) {
                out.write((buffer >> (bitsLeft - 8)) & 0xFF);
                bitsLeft -= 8;
            }
        }
        return out.toByteArray();
    }

    private String extract2FaKeyFromScreen(AccessibilityNodeInfo root) {
        String all = collectAllText(root);
        // Find Base32-like groups such as "TWI5 DXVX QIZ2 GP2X"
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\\b[A-Z2-7]{3,8}(?:\\s+[A-Z2-7]{3,8}){2,6}\\b")
                .matcher(all.toUpperCase(java.util.Locale.US));
        while (m.find()) {
            String candidate = m.group().trim();
            String compact = candidate.replaceAll("\\s+", "");
            if (compact.length() >= 12 && !compact.equals("INSTRUCTIONS")
                    && !compact.equals("AUTHENTICATOR") && !compact.equals("ENTERCODE")) {
                return candidate;
            }
        }
        return "";
    }

    private String collectAllText(AccessibilityNodeInfo node) {
        StringBuilder sb = new StringBuilder();
        collectTextRecursive(node, sb, 0);
        return sb.toString();
    }

    private void collectTextRecursive(AccessibilityNodeInfo node, StringBuilder sb, int depth) {
        if (node == null || depth > 35) return;
        if (node.isVisibleToUser()) {
            if (node.getText() != null) sb.append(node.getText()).append(' ');
            if (node.getContentDescription() != null) sb.append(node.getContentDescription()).append(' ');
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            collectTextRecursive(node.getChild(i), sb, depth + 1);
        }
    }

    private void runTwoFaPostOtpFlow(final int sid, final int step) {
        if (session.get() != sid) {
            busyFlow = false;
            return;
        }
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) {
                if (step < 30) h.postDelayed(() -> runTwoFaPostOtpFlow(sid, step + 1), 650);
                else busyFlow = false;
                return;
            }

            String screenLower = collectAllText(root).toLowerCase();

            // 1. On "Enter code" screen: generate 6-digit TOTP from saved 2FA key, fill box, tap Next, and exit app
            if (screenLower.contains("enter the 6-digit code") || screenLower.contains("enter code")) {
                AccessibilityNodeInfo codeBox = findCodeInputBox(root);
                String twoFaKey = sp().getString("two_fa_key", "");
                String code = generateTotp6(twoFaKey);
                if (codeBox != null && !code.isEmpty()) {
                    setText(codeBox, code, true);
                    Toast.makeText(this, "2FA কোড বসানো হয়েছে: " + code, Toast.LENGTH_SHORT).show();
                    h.postDelayed(() -> tapNextAndExitTargetApp(sid, 0), 550);
                    return;
                }
            }

            // 2. On "Instructions for setup" screen (has "Copy key" and "Enter code"):
            if (screenLower.contains("copy key") || screenLower.contains("instructions for setup")) {
                String foundKey = extract2FaKeyFromScreen(root);
                if (!foundKey.isEmpty()) {
                    sp().edit().putString("two_fa_key", foundKey).apply();
                    String activeNum = sp().getString("last_active_number", "");
                    if (!activeNum.isEmpty()) {
                        FloatingService.appendCreatedAccount(this, activeNum, foundKey);
                    }
                }
                AccessibilityNodeInfo copyBtn = findNodeByWords(root, new String[]{"copy key"}, 0);
                if (copyBtn != null) tapNode(copyBtn);
                h.postDelayed(() -> {
                    AccessibilityNodeInfo r2 = getRootInActiveWindow();
                    if (r2 != null) {
                        AccessibilityNodeInfo enterCodeBtn = findNodeByWords(r2, new String[]{"enter code"}, 0);
                        if (enterCodeBtn != null) {
                            tapNode(enterCodeBtn);
                            Toast.makeText(this, "2FA Key সেভ ও কপি হয়েছে ✔", Toast.LENGTH_SHORT).show();
                        }
                    }
                    h.postDelayed(() -> runTwoFaPostOtpFlow(sid, step + 1), 700);
                }, 350);
                return;
            }

            // 3. On "Set up extra protection" screen -> tap "Get started"
            AccessibilityNodeInfo getStarted = findNodeByWords(root, new String[]{"get started"}, 0);
            if (getStarted != null) {
                tapNode(getStarted);
                h.postDelayed(() -> runTwoFaPostOtpFlow(sid, step + 1), 700);
                return;
            }

            // 4. On "Login and security" screen -> tap "Two-factor authentication"
            AccessibilityNodeInfo twoFaOpt = findNodeByWords(root, new String[]{"two-factor authentication"}, 0);
            if (twoFaOpt != null) {
                tapNode(twoFaOpt);
                h.postDelayed(() -> runTwoFaPostOtpFlow(sid, step + 1), 700);
                return;
            }

            // 5. On "Meta Account" screen -> tap "Login and security"
            AccessibilityNodeInfo loginSec = findNodeByWords(root, new String[]{"login and security"}, 0);
            if (loginSec != null) {
                tapNode(loginSec);
                h.postDelayed(() -> runTwoFaPostOtpFlow(sid, step + 1), 700);
                return;
            }

            // 6. On "Settings" screen -> tap "Meta Account" (scroll down if needed)
            AccessibilityNodeInfo metaAcc = findNodeByWords(root, new String[]{"meta account"}, 0);
            if (metaAcc != null && !screenLower.contains("control how your account works")) {
                tapNode(metaAcc);
                h.postDelayed(() -> runTwoFaPostOtpFlow(sid, step + 1), 700);
                return;
            }

            // 7. On drawer / menu screen -> tap bottom-right Settings gear icon if visible
            if (screenLower.contains("new chat") || screenLower.contains("devices")) {
                if (tapBottomRightSettingsGear(root)) {
                    h.postDelayed(() -> runTwoFaPostOtpFlow(sid, step + 1), 700);
                    return;
                }
            }

            // 8. On main Meta AI home screen -> tap top-left menu (hamburger) button
            if (screenLower.contains("meta ai") && !screenLower.contains("settings") && !screenLower.contains("login and security")) {
                AccessibilityNodeInfo menuBtn = findTopLeftMenuButton(root);
                if (menuBtn != null) {
                    tapNode(menuBtn);
                    h.postDelayed(() -> runTwoFaPostOtpFlow(sid, step + 1), 700);
                    return;
                }
            }

            // Scroll down on Settings / Meta Account / Login and security if target not yet visible
            if (step % 2 == 1) {
                scrollScreenForward(root);
            }
        } catch (Exception ignored) {
        }

        if (step < 35) {
            h.postDelayed(() -> runTwoFaPostOtpFlow(sid, step + 1), 650);
        } else {
            busyFlow = false;
        }
    }

    private AccessibilityNodeInfo findCodeInputBox(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> edits = new ArrayList<>();
        collectEditable(root, edits, 0);
        for (AccessibilityNodeInfo e : edits) {
            if (e.isEditable() && e.isVisibleToUser()) return e;
        }
        return null;
    }

    private AccessibilityNodeInfo findTopLeftMenuButton(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> all = new ArrayList<>();
        collectClickableOrAll(root, all, 0);
        Rect screen = new Rect();
        root.getBoundsInScreen(screen);
        int maxX = screen.width() > 0 ? (int) (screen.width() * 0.25f) : 250;
        int maxY = screen.height() > 0 ? (int) (screen.height() * 0.18f) : 350;
        for (AccessibilityNodeInfo n : all) {
            if (!n.isVisibleToUser()) continue;
            Rect r = new Rect();
            n.getBoundsInScreen(r);
            if (!r.isEmpty() && r.left < maxX && r.top < maxY && r.width() > 20 && r.height() > 20) {
                return n;
            }
        }
        return null;
    }

    private boolean tapBottomRightSettingsGear(AccessibilityNodeInfo root) {
        AccessibilityNodeInfo gearNode = findNodeByWords(root, new String[]{"settings", "সেটিংস"}, 0);
        if (gearNode != null && tapNode(gearNode)) return true;
        Rect screen = new Rect();
        root.getBoundsInScreen(screen);
        if (!screen.isEmpty() && Build.VERSION.SDK_INT >= 24) {
            float cx = screen.right - screen.width() * 0.28f;
            float cy = screen.bottom - screen.height() * 0.055f;
            Path p = new Path();
            p.moveTo(cx, cy);
            GestureDescription.StrokeDescription s = new GestureDescription.StrokeDescription(p, 0, 60);
            GestureDescription.Builder gb = new GestureDescription.Builder();
            gb.addStroke(s);
            return dispatchGesture(gb.build(), null, null);
        }
        return false;
    }

    private void scrollScreenForward(AccessibilityNodeInfo root) {
        if (root != null && root.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) return;
        if (root != null && Build.VERSION.SDK_INT >= 24) {
            Rect r = new Rect();
            root.getBoundsInScreen(r);
            if (!r.isEmpty()) {
                float cx = r.exactCenterX();
                float sy = r.top + r.height() * 0.75f;
                float ey = r.top + r.height() * 0.25f;
                Path p = new Path();
                p.moveTo(cx, sy);
                p.lineTo(cx, ey);
                GestureDescription.StrokeDescription s = new GestureDescription.StrokeDescription(p, 0, 180);
                GestureDescription.Builder gb = new GestureDescription.Builder();
                gb.addStroke(s);
                dispatchGesture(gb.build(), null, null);
            }
        }
    }

    private void collectClickableOrAll(AccessibilityNodeInfo node, List<AccessibilityNodeInfo> out, int depth) {
        if (node == null || depth > 35) return;
        out.add(node);
        for (int i = 0; i < node.getChildCount(); i++) {
            collectClickableOrAll(node.getChild(i), out, depth + 1);
        }
    }

    private void tapNextAndExitTargetApp(final int sid, final int attempt) {
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null && attempt == 0) {
                AccessibilityNodeInfo nextBtn = findNextActionButton(root, 0);
                if (nextBtn != null) tapNode(nextBtn);
            }
        } catch (Exception ignored) {
        }
        h.postDelayed(() -> {
            // Return to Home screen to exit the target app cleanly
            performGlobalAction(GLOBAL_ACTION_HOME);
            sp().edit().putBoolean("ready_for_fresh_cycle", true).apply();
            busyFlow = false;
            session.incrementAndGet();
            pendingOtp = null;
            Toast.makeText(this, "কাজ সম্পন্ন ও অ্যাপ থেকে এক্সিট হয়েছে ✔", Toast.LENGTH_SHORT).show();
        }, attempt == 0 ? 750 : 200);
    }

}
