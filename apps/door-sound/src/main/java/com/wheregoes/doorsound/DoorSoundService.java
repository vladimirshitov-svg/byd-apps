package com.wheregoes.doorsound;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.hardware.bydauto.bodywork.BYDAutoBodyworkDevice;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.FileWriter;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class DoorSoundService extends Service {
    static final String TAG = "DoorSoundService";
    private static final String CHANNEL_ID = "door_sound_service";
    private static final int NOTIFICATION_ID = 1;

    static final String PREF_NAME = "door_sound_prefs";
    static final String KEY_ENABLED = "enabled";
    static final String KEY_LAST_EVENT = "last_event";
    static final int DEFAULT_VOLUME = 10;

    // ---- endless AVAS loop (runs inside the service, so it survives closing the app)

    static final String ACTION_LOOP_START = "com.wheregoes.doorsound.LOOP_START";
    static final String ACTION_LOOP_STOP = "com.wheregoes.doorsound.LOOP_STOP";
    static final String EXTRA_PATTERN = "pattern";
    static final String EXTRA_GAP_MS = "gap_ms";
    /** Saved so the loop comes back by itself after the system kills and restarts the service. */
    static final String KEY_LOOP_ON = "loop_on";
    static final String KEY_LOOP_PATTERN = "loop_pattern";
    static final String KEY_LOOP_GAP_MS = "loop_gap_ms";
    /** How often the loop checks that its thread is alive and renews the wake lock. */
    private static final long LOOP_KEEPALIVE_MS = 10_000L;

    static volatile boolean sLoopActive = false;
    /** True while the loop is armed but silenced because the car is over the speed limit. */
    static volatile boolean sLoopPausedBySpeed = false;
    static volatile double sLastSpeedKmh = -1;

    /** 0 = no limit. The loop goes quiet at this speed and comes back below it. */
    static final String KEY_SPEED_LIMIT = "loop_speed_limit_kmh";
    static final int DEFAULT_SPEED_LIMIT_KMH = 30;
    static final int[] SPEED_LIMIT_CHOICES_KMH = {0, 20, 30, 40, 50, 60};
    private static final long SPEED_POLL_MS = 2_000L;
    /** Resume this far below the limit, so hovering around it does not flap. */
    private static final double SPEED_HYSTERESIS_KMH = 2.0;

    /**
     * Held only long enough to outlive a sound. The old code acquired with no
     * timeout and released only in onDestroy, which a kill skips -- so a killed
     * service left the CPU pinned awake until the next reboot.
     */
    private static final long WAKE_LOCK_TIMEOUT_MS = 10 * 60 * 1000L;

    /** API 29 clamps periodic jobs to 15 minutes; ask for exactly that. */
    private static final long RESTART_PERIOD_MS = 15 * 60 * 1000L;

    /**
     * Fallback for vehicles that never push onAutoSystemStateChanged. Reporters
     * had door events working and lock/unlock silent, which is exactly what an
     * event-only service does on a car that reports the lock state but never
     * announces it. Cabin has always polled; this app did not. The pushed path
     * still fires instantly, so polling only adds a floor.
     */
    private static final long POLL_INTERVAL_MS = 10_000L;

    /**
     * How long the poll and the wake lock stay alive after the last event or
     * power change, in minutes. `0` means "until the car powers up again": the
     * setting someone needs when they want a lock sound hours after parking.
     *
     * The default stays 10 minutes because an open window keeps the SoC out of
     * suspend, and a parked DiLink 3 unit does suspend -- it is not rebooted by
     * switching the car off, so the only thing standing between this service and
     * the next drive is deep sleep.
     */
    static final String KEY_PARK_WATCH_MIN = "park_watch_minutes";
    static final int PARK_WATCH_DEFAULT_MIN = 10;
    /** Offered by the header pill, in order; 0 = until power returns. */
    static final int[] PARK_WATCH_CHOICES_MIN = {10, 30, 60, 0};

    /** Clock slack below which a poll gap is scheduling jitter rather than deep sleep. */
    private static final long SUSPEND_SLACK_MS = 2_000L;

    /** Backoff for a listener registration that races BYD's own `auto` service. */
    private static final long[] RETRY_DELAYS_MS = {2_000L, 5_000L, 10_000L, 30_000L};
    private static final long RETRY_DELAY_STEADY_MS = 60_000L;

    /** Debug log is self-limiting; no setting to forget to turn off. */
    private static final long LOG_MAX_BYTES = 512 * 1024L;

    private static volatile boolean sRunning = false;

    /**
     * Diagnostic snapshot for {@link DiagnosticsActivity}. Process scoped on
     * purpose: after a kill these read back as zero/false, which is itself the
     * answer to "was the service alive when I locked the car".
     */
    static volatile long sStartedAtMs = 0L;
    static volatile boolean sListenerOk = false;
    static volatile boolean sAvasAvailable = false;
    static volatile int sLastLockRaw = -1;
    static volatile int sLastPower = -1;
    static volatile long sLastPollMs = 0L;
    /** Deep-sleep evidence: how often the SoC suspended between polls, and the worst one. */
    static volatile int sSuspendCount = 0;
    static volatile long sSuspendLongestMs = 0L;
    /** Monotonic deadline of the current watch window; Long.MAX_VALUE while unlimited. */
    static volatile long sWatchUntilRealtimeMs = 0L;

    private PowerManager.WakeLock wakeLock;
    private BYDAutoBodyworkDevice bodyworkDevice;
    private BodyworkHandler bodyworkListener;
    private MediaPlayer activePlayer;
    private Handler mainHandler;
    private AvasPlayer avasPlayer;
    private int maxStreamVolume = 15;
    private int retryAttempt = 0;

    private int loopPattern = -1;
    private int loopGapMs = 1000;

    private Object speedDevice;
    private Method speedMethod;
    private boolean speedErrorLogged = false;

    private HandlerThread ioThread;
    private Handler io;
    /**
     * Deadline for the poll and the wake lock on the monotonic clock, which counts
     * suspended time; the old wall-clock version moved whenever the head unit's
     * clock resynced. Long.MAX_VALUE when the window is unlimited.
     */
    private volatile long watchUntilRealtimeMs;
    /** Previous poll on both clocks: their divergence is deep sleep. */
    private long lastPollRealtimeMs = 0L;
    private long lastPollUptimeMs = 0L;
    private int lastPolledState = -1;
    private int lastPolledPower = -1;
    private int lastDispatchedPower = -1;

    private final Runnable registerRetry = this::registerBodyworkListener;
    /** Method reference, not an anonymous class: d8 8.2.2 cannot dex those. */
    private final Runnable pollTick = this::pollAndReschedule;
    private final Runnable loopKeepAlive = this::loopKeepAliveTick;
    private final Runnable speedTick = this::speedCheck;

    public static boolean isRunning() {
        return sRunning;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        log("=== Service onCreate START ===");
        mainHandler = new Handler(Looper.getMainLooper());
        maxStreamVolume = ((AudioManager) getSystemService(AUDIO_SERVICE))
                .getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        createNotificationChannel();
        startForeground(NOTIFICATION_ID, buildNotification());
        acquireWakeLock();
        avasPlayer = new AvasPlayer(new BydPermissionContext(this));
        sAvasAvailable = avasPlayer.isAvailable();
        log("AVAS player available: " + sAvasAvailable);
        // One serialised thread for every vehicle read; getPowerLevel() used to
        // run on the main looper.
        ioThread = new HandlerThread("doorsound-io");
        ioThread.start();
        io = new Handler(ioThread.getLooper());
        io.post(this::registerBodyworkListener);
        scheduleRestarter();
        sStartedAtMs = System.currentTimeMillis();
        sRunning = true;

        // The loop was on when the service died (kill, reboot): bring it back.
        SharedPreferences prefs = getSharedPreferences(PREF_NAME, MODE_PRIVATE);
        if (prefs.getBoolean(KEY_LOOP_ON, false)) {
            log("loop: resuming after restart");
            startLoop(prefs.getInt(KEY_LOOP_PATTERN, AvasPlayer.PATTERN_NONE),
                    prefs.getInt(KEY_LOOP_GAP_MS, 1000));
        }
        log("=== Service onCreate COMPLETE ===");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // Re-arm rather than ignore: the activity calls startForegroundService
        // after changing KEY_PARK_WATCH_MIN, and a window armed under the old
        // value would otherwise hold until the next vehicle event.
        armWatch();
        if (intent != null && intent.getAction() != null) {
            String action = intent.getAction();
            if (ACTION_LOOP_START.equals(action)) {
                startLoop(intent.getIntExtra(EXTRA_PATTERN, AvasPlayer.PATTERN_NONE),
                        intent.getIntExtra(EXTRA_GAP_MS, 1000));
            } else if (ACTION_LOOP_STOP.equals(action)) {
                stopLoop();
            }
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        sRunning = false;
        sLoopActive = false;
        sLoopPausedBySpeed = false;
        if (mainHandler != null) {
            mainHandler.removeCallbacks(loopKeepAlive);
        }
        if (io != null) {
            io.removeCallbacksAndMessages(null);
        }
        unregisterBodyworkListener();
        releasePlayer();
        if (avasPlayer != null) {
            avasPlayer.stop();
        }
        releaseWakeLock();
        if (ioThread != null) {
            ioThread.quitSafely();
        }
        super.onDestroy();
    }

    // ------------------------------------------------------------ endless loop

    private void startLoop(int pattern, int gapMs) {
        if (pattern < 0 || avasPlayer == null || !avasPlayer.isAvailable()) {
            log("loop: cannot start (pattern=" + pattern + ", AVAS available="
                    + sAvasAvailable + ")");
            stopLoop();
            return;
        }
        loopPattern = pattern;
        loopGapMs = Math.max(gapMs, 100);
        getSharedPreferences(PREF_NAME, MODE_PRIVATE).edit()
                .putBoolean(KEY_LOOP_ON, true)
                .putInt(KEY_LOOP_PATTERN, loopPattern)
                .putInt(KEY_LOOP_GAP_MS, loopGapMs)
                .apply();
        sLoopActive = true;
        sLoopPausedBySpeed = false;
        acquireWakeLock();
        avasPlayer.playLoop(loopPattern, loopGapMs);
        mainHandler.removeCallbacks(loopKeepAlive);
        mainHandler.postDelayed(loopKeepAlive, LOOP_KEEPALIVE_MS);
        log("loop: started, pattern=" + loopPattern + " gap=" + loopGapMs + "ms");
        if (io != null) {
            io.removeCallbacks(speedTick);
            io.post(speedTick);
        }
    }

    private void stopLoop() {
        boolean wasActive = sLoopActive;
        sLoopActive = false;
        sLoopPausedBySpeed = false;
        if (io != null) {
            io.removeCallbacks(speedTick);
        }
        mainHandler.removeCallbacks(loopKeepAlive);
        SharedPreferences prefs = getSharedPreferences(PREF_NAME, MODE_PRIVATE);
        prefs.edit().putBoolean(KEY_LOOP_ON, false).apply();
        if (wasActive && avasPlayer != null) {
            avasPlayer.stop();
        }
        log("loop: stopped");
        // The service may exist only for the loop (master switch off): then it
        // has nothing left to do.
        if (!prefs.getBoolean(KEY_ENABLED, false)) {
            stopSelf();
        }
    }

    /** main thread. Keeps the CPU awake and revives the loop thread if it ever died. */
    private void loopKeepAliveTick() {
        if (!sLoopActive) {
            return;
        }
        acquireWakeLock();
        if (avasPlayer != null && !avasPlayer.isPlaying() && !sLoopPausedBySpeed) {
            log("loop: player was not running, restarting");
            avasPlayer.playLoop(loopPattern, loopGapMs);
        }
        mainHandler.postDelayed(loopKeepAlive, LOOP_KEEPALIVE_MS);
    }

    // ------------------------------------------------------------- speed limit

    /** io thread. Reads the speed and leaves the decision to the main thread. */
    private void speedCheck() {
        if (!sLoopActive) {
            return;
        }
        int limit = getSharedPreferences(PREF_NAME, MODE_PRIVATE)
                .getInt(KEY_SPEED_LIMIT, DEFAULT_SPEED_LIMIT_KMH);
        if (limit > 0) {
            double kmh = readSpeedKmh();
            sLastSpeedKmh = kmh;
            if (kmh >= 0) {
                mainHandler.post(() -> applySpeed(kmh, limit));
            }
        } else if (sLoopPausedBySpeed) {
            mainHandler.post(() -> applySpeed(0, 0));
        }
        io.removeCallbacks(speedTick);
        io.postDelayed(speedTick, SPEED_POLL_MS);
    }

    /** main thread. Silences the loop above the limit and brings it back below it. */
    private void applySpeed(double kmh, int limit) {
        if (!sLoopActive || avasPlayer == null) {
            sLoopPausedBySpeed = false;
            return;
        }
        if (limit <= 0) {
            if (sLoopPausedBySpeed) {
                sLoopPausedBySpeed = false;
                avasPlayer.playLoop(loopPattern, loopGapMs);
                log("loop: speed limit switched off, resumed");
            }
            return;
        }
        if (!sLoopPausedBySpeed && kmh >= limit) {
            sLoopPausedBySpeed = true;
            avasPlayer.stop();
            log("loop: paused at " + Math.round(kmh) + " km/h (limit " + limit + ")");
        } else if (sLoopPausedBySpeed && kmh < limit - SPEED_HYSTERESIS_KMH) {
            sLoopPausedBySpeed = false;
            avasPlayer.playLoop(loopPattern, loopGapMs);
            log("loop: resumed at " + Math.round(kmh) + " km/h (limit " + limit + ")");
        }
    }

    /**
     * io thread. Reflection on purpose: the speed class is not among the stubs
     * this app compiles against. Returns a negative number when the speed
     * cannot be read, and the loop then simply keeps playing.
     */
    private double readSpeedKmh() {
        try {
            if (speedMethod == null) {
                Class<?> cls = Class.forName("android.hardware.bydauto.speed.BYDAutoSpeedDevice");
                Method getInstance = cls.getMethod("getInstance", Context.class);
                speedDevice = getInstance.invoke(null, new BydPermissionContext(this));
                speedMethod = cls.getMethod("getCurrentSpeed");
                log("speed: device ready");
            }
            Object result = speedMethod.invoke(speedDevice);
            return Math.abs(((Number) result).doubleValue());
        } catch (Throwable t) {
            speedMethod = null;
            if (!speedErrorLogged) {
                speedErrorLogged = true;
                log("speed: cannot read: " + t);
            }
            return -1;
        }
    }

    // ------------------------------------------------------------ notification

    private void createNotificationChannel() {
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, getString(R.string.service_channel),
                NotificationManager.IMPORTANCE_LOW);
        channel.setShowBadge(false);
        getSystemService(NotificationManager.class).createNotificationChannel(channel);
    }

    private Notification buildNotification() {
        Intent intent = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE);

        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(getString(R.string.service_running))
                .setSmallIcon(R.drawable.ic_notification)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    // -------------------------------------------------------------- wake lock

    private synchronized void acquireWakeLock() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "doorsound:service");
                wakeLock.setReferenceCounted(false);
            }
            wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS);
        } catch (Exception e) {
            Log.w(TAG, "wake lock unavailable", e);
        }
    }

    private synchronized void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
    }

    /**
     * Called from {@link BodyworkHandler#onPowerLevelChanged(int)} and from the
     * poll. Parking re-arms the window instead of ending it: the old code released
     * the wake lock on BODYWORK_POWER_LEVEL_OFF, which is the exact moment before
     * someone locks the car and walks away -- the one event they wanted a sound for.
     */
    void onPowerLevel(int level) {
        log("Power level: " + level);
        armWatch();
    }

    /**
     * Extends the poll-and-wake-lock window to whatever {@link #KEY_PARK_WATCH_MIN}
     * asks for. The lock stays bounded even when the window is unlimited: every
     * poll re-acquires it with {@link #WAKE_LOCK_TIMEOUT_MS}, so a killed service
     * cannot pin the CPU -- the lock simply expires.
     */
    private void armWatch() {
        int minutes = getSharedPreferences(PREF_NAME, MODE_PRIVATE)
                .getInt(KEY_PARK_WATCH_MIN, PARK_WATCH_DEFAULT_MIN);
        watchUntilRealtimeMs = minutes <= 0
                ? Long.MAX_VALUE
                : SystemClock.elapsedRealtime() + minutes * 60_000L;
        sWatchUntilRealtimeMs = watchUntilRealtimeMs;
        acquireWakeLock();
        if (io != null) {
            io.removeCallbacks(pollTick);
            io.postDelayed(pollTick, POLL_INTERVAL_MS);
        }
    }

    /** io thread. */
    private void pollAndReschedule() {
        if (bodyworkDevice == null || bodyworkListener == null) {
            return;
        }
        long realNow = SystemClock.elapsedRealtime();
        // While the loop runs the wake lock belongs to the loop, so a closed
        // watch window must not release it.
        if (realNow > watchUntilRealtimeMs && !sLoopActive) {
            log("poll: watch window closed, pushed events only");
            releaseWakeLock();
            return;
        }
        // The lock is always timed, so a window longer than the timeout has to
        // renew it; a bare acquire() would outlive a kill and pin the CPU.
        acquireWakeLock();
        noteSuspend(realNow);
        try {
            int state = bodyworkDevice.getAutoSystemState();
            int power = bodyworkDevice.getPowerLevel();
            sLastLockRaw = state;
            sLastPower = power;
            sLastPollMs = System.currentTimeMillis();
            if (state != lastPolledState || power != lastPolledPower) {
                log("poll: lock raw=" + state + " power=" + power);
                lastPolledState = state;
                lastPolledPower = power;
            }
            // Unconditional: onAutoSystemStateChanged already drops equal values,
            // so a car that does push the event cannot fire twice.
            bodyworkListener.onAutoSystemStateChanged(state);
            if (power != lastDispatchedPower) {
                lastDispatchedPower = power;
                onPowerLevel(power);
            }
        } catch (Throwable t) {
            log("poll failed: " + t.getClass().getName() + ": " + t.getMessage());
        }
        // removeCallbacks first: fire() and onPowerLevel() also re-arm the tick,
        // and two pending ticks would double the poll rate for good.
        io.removeCallbacks(pollTick);
        io.postDelayed(pollTick, POLL_INTERVAL_MS);
    }

    /**
     * Deep sleep leaves a mark: {@code elapsedRealtime()} counts suspended time,
     * {@code uptimeMillis()} does not. A divergence across one poll interval is
     * the head unit's SoC having suspended, which is the whole difference between
     * "the service was killed" and "the service was frozen" in every report about
     * the car being switched off -- and it is reportable from a Diagnostics photo
     * instead of an adb session.
     */
    private void noteSuspend(long realNow) {
        long upNow = SystemClock.uptimeMillis();
        if (lastPollRealtimeMs != 0L) {
            long slept = (realNow - lastPollRealtimeMs) - (upNow - lastPollUptimeMs);
            if (slept > SUSPEND_SLACK_MS) {
                sSuspendCount++;
                if (slept > sSuspendLongestMs) {
                    sSuspendLongestMs = slept;
                }
                log("poll: suspended " + (slept / 1000) + "s since the previous poll");
            }
        }
        lastPollRealtimeMs = realNow;
        lastPollUptimeMs = upNow;
    }

    // --------------------------------------------------------------- listener

    /** io thread. */
    private void registerBodyworkListener() {
        try {
            bodyworkDevice = BYDAutoBodyworkDevice.getInstance(new BydPermissionContext(this));
            log("Got bodywork device, power=" + bodyworkDevice.getPowerLevel());
            bodyworkListener = new BodyworkHandler(this);
            bodyworkDevice.registerListener(bodyworkListener);
            bodyworkListener.primeLockState(bodyworkDevice.getAutoSystemState());
            log("Listener registered OK (attempt " + (retryAttempt + 1) + ")");
            retryAttempt = 0;
            sListenerOk = true;
            armWatch();
        } catch (Throwable e) {
            // Giving up here left the app permanently deaf whenever a boot-start
            // beat BYD's own service into existence. Retry instead.
            sListenerOk = false;
            long delay = retryAttempt < RETRY_DELAYS_MS.length
                    ? RETRY_DELAYS_MS[retryAttempt]
                    : RETRY_DELAY_STEADY_MS;
            retryAttempt++;
            Log.w(TAG, "registerListener failed, retry #" + retryAttempt + " in " + delay + "ms", e);
            log("FAILED to register (attempt " + retryAttempt + "): "
                    + e.getClass().getName() + ": " + e.getMessage()
                    + " -- retrying in " + delay + "ms");
            io.removeCallbacks(registerRetry);
            io.postDelayed(registerRetry, delay);
        }
    }

    private void unregisterBodyworkListener() {
        if (bodyworkDevice != null && bodyworkListener != null) {
            try {
                bodyworkDevice.unregisterListener(bodyworkListener);
            } catch (Exception ignored) {
            }
        }
    }

    // ------------------------------------------------------------------ events

    /** Single entry point for every event; description is already localised. */
    void fire(SoundEvent event, String description) {
        armWatch();
        log("EVENT: " + event.name + " - " + description);
        setLastEvent(description);
        playSoundIfEnabled(event);
        playPatternIfEnabled(event);
    }

    String doorName(int area) {
        switch (area) {
            case BYDAutoBodyworkDevice.BODYWORK_CMD_DOOR_LEFT_FRONT:
                return getString(R.string.door_left_front);
            case BYDAutoBodyworkDevice.BODYWORK_CMD_DOOR_RIGHT_FRONT:
                return getString(R.string.door_right_front);
            case BYDAutoBodyworkDevice.BODYWORK_CMD_DOOR_LEFT_REAR:
                return getString(R.string.door_left_rear);
            case BYDAutoBodyworkDevice.BODYWORK_CMD_DOOR_RIGHT_REAR:
                return getString(R.string.door_right_rear);
            case BYDAutoBodyworkDevice.BODYWORK_CMD_DOOR_HOOD:
                return getString(R.string.event_hood);
            case BYDAutoBodyworkDevice.BODYWORK_CMD_DOOR_LUGGAGE_DOOR:
                return getString(R.string.event_trunk);
            default:
                return getString(R.string.door_unknown, area);
        }
    }

    private void playSoundIfEnabled(SoundEvent event) {
        SharedPreferences prefs = getSharedPreferences(PREF_NAME, MODE_PRIVATE);
        if (!prefs.getBoolean(KEY_ENABLED, false)) {
            log("  master switch off, no interior sound");
            return;
        }
        if (!prefs.getBoolean(event.enabledKey, true)) {
            log("  " + event.enabledKey + " off, no interior sound");
            return;
        }
        String path = prefs.getString(event.pathKey, null);
        if (path == null || path.isEmpty()) {
            log("  no file selected for " + event.name);
            return;
        }
        int volume = prefs.getInt(event.volumeKey, DEFAULT_VOLUME);
        log("  playing " + new File(path).getName() + " at volume " + volume
                + "/" + maxStreamVolume);
        acquireWakeLock();
        mainHandler.post(new SoundPlayer(this, path, volume, maxStreamVolume));
    }

    private void playPatternIfEnabled(SoundEvent event) {
        SharedPreferences prefs = getSharedPreferences(PREF_NAME, MODE_PRIVATE);
        if (!prefs.getBoolean(KEY_ENABLED, false)) {
            return;
        }
        if (sLoopActive) {
            // The endless loop owns the exterior speaker; a one-shot pattern
            // would cut it off.
            log("  loop is running, no AVAS pattern for this event");
            return;
        }
        if (!prefs.getBoolean(event.outsideEnabledKey, false)) {
            log("  " + event.outsideEnabledKey + " off, no AVAS pattern");
            return;
        }
        int pattern = prefs.getInt(event.outsidePatternKey, AvasPlayer.PATTERN_NONE);
        if (pattern >= 0 && avasPlayer != null && avasPlayer.isAvailable()) {
            log("  playing AVAS pattern " + pattern);
            acquireWakeLock();
            avasPlayer.play(pattern);
        }
    }

    private void setLastEvent(String event) {
        String msg = event + " @ " + android.text.format.DateFormat
                .format("HH:mm:ss", System.currentTimeMillis());
        getSharedPreferences(PREF_NAME, MODE_PRIVATE)
                .edit().putString(KEY_LAST_EVENT, msg).apply();
    }

    // ----------------------------------------------------------------- players

    void releasePlayer() {
        if (activePlayer != null) {
            try {
                activePlayer.release();
            } catch (Exception ignored) {
            }
            activePlayer = null;
        }
    }

    void setActivePlayer(MediaPlayer mp) {
        activePlayer = mp;
    }

    MediaPlayer getActivePlayer() {
        return activePlayer;
    }

    // ----------------------------------------------------------------- logging

    /**
     * Goes to logcat, which is what `adb logcat -d | grep DoorSound` needs, plus
     * an app-private external file for users reporting issues. The old version
     * wrote only to /sdcard/Download, where WRITE_EXTERNAL_STORAGE is denied on
     * API 29 -- so the file never existed and none of the 21 call sites produced
     * any diagnostics at all.
     */
    void log(String msg) {
        Log.d(TAG, msg);
        try {
            File dir = getExternalFilesDir(null);
            if (dir == null) {
                return;
            }
            File logFile = new File(dir, "doorsound-log.txt");
            // ponytail: truncate rather than rotate; upgrade to a rolling file
            // only if someone actually needs the older half.
            if (logFile.length() > LOG_MAX_BYTES) {
                logFile.delete();
            }
            String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
                    .format(new Date());
            FileWriter fw = new FileWriter(logFile, true);
            fw.write(ts + " " + msg + "\n");
            fw.close();
        } catch (Exception ignored) {
        }
    }

    // ---------------------------------------------------------------- restarter

    private void scheduleRestarter() {
        try {
            JobScheduler js = (JobScheduler) getSystemService(JOB_SCHEDULER_SERVICE);
            JobInfo job = new JobInfo.Builder(RestarterJobService.JOB_ID,
                    new ComponentName(this, RestarterJobService.class))
                    .setPeriodic(RESTART_PERIOD_MS)
                    .setPersisted(true)
                    .build();
            js.schedule(job);
            log("Restarter scheduled every " + (RESTART_PERIOD_MS / 60000) + " min");
        } catch (Exception e) {
            Log.e(TAG, "Failed to schedule restarter", e);
        }
    }
}
