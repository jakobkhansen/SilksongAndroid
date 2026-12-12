package dev.silksong.shell;

import android.content.Context;
import android.os.Build;
import android.os.PerformanceHintManager;
import android.os.Process;
import android.util.Log;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

// Tells Android how long each frame may take, so the CPU runs fast enough to
// make the compositor's pickup (issue #17).
//
// Android's CPU governor picks clock speeds from how busy the CPU is. A game
// capped at 60 fps is idle for part of every frame, so the governor slows the
// cores down until the frame just about fills the time -- on the AYN Thor to
// about 1.5 GHz, where a frame finished within a millisecond of the
// compositor picking it up. With the stock queue a late frame only waits its
// turn. With Direct present (see DirectPresent) nothing is queued, so a late
// frame is skipped and the one before it is shown twice: on a 60 Hz panel
// about one frame in four did that.
//
// A performance hint session (ADPF, Android 12+) is how a game tells the
// system its deadline: it names its threads, says how long each frame may
// take, and reports how long each one did. The governor then raises the clocks
// just enough to meet that, and no further.
//
// The target follows the system's own per-frame deadline (Choreographer's
// frame timeline, Android 13+) rather than a fixed share of the frame,
// because how far ahead the system schedules a frame depends on the refresh
// rate: about 15 ms from the game starting a frame to the pickup at 60 Hz,
// about 12 ms at 120 Hz. A game slower than the display -- 60 fps on 120 Hz --
// aims at a later refresh and gets the extra time added. MARGIN_NS is taken
// off for the gap between the vsync and the game actually starting its frame
// (about 2 ms) and for a frame that runs long.
//
// Only active with Direct present, the mode that needs the deadline.
final class FrameDeadline
{
    private static final String TAG = "SilksongFrameDeadline";
    static final long MARGIN_NS = 4_000_000L;
    static final long MIN_TARGET_NS = 2_000_000L;
    private static final long LOG_EVERY_NS = 10_000_000_000L;

    private static volatile boolean s_enabled;
    private static volatile long s_windowNs;
    private static volatile long s_periodNs;
    private static long s_lastVsyncNs;

    private static Context s_context;
    private static PerformanceHintManager.Session s_session;
    private static boolean s_failed;
    private static long s_targetNs;
    private static long s_lastReportNs;
    private static long s_intervalNs;
    private static long s_nextLogNs;
    private static long s_workSum, s_workMax;
    private static int s_workCount;

    private FrameDeadline() { }

    static void enable(Context context)
    {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return;
        s_context = context.getApplicationContext();
        s_enabled = true;
    }

    // From DirectPresent's vsync thread, every refresh.
    static void onVsync(long frameTimeNanos, long deadlineNanos)
    {
        if (s_lastVsyncNs != 0)
        {
            long d = frameTimeNanos - s_lastVsyncNs;
            if (d > 2_000_000L && d < 50_000_000L)
                s_periodNs = s_periodNs == 0 ? d : (s_periodNs * 7 + d) / 8;
        }
        s_lastVsyncNs = frameTimeNanos;
        long window = deadlineNanos - frameTimeNanos;
        if (window > 0 && window < 100_000_000L) s_windowNs = window;
    }

    /**
     * The work target for one frame. A game slower than the display aims at a
     * later refresh, and every whole refresh its frame interval spans beyond
     * the first is added to its window.
     */
    static long target(long windowNs, long periodNs, long gameIntervalNs)
    {
        long extra = 0;
        if (periodNs > 0 && gameIntervalNs > periodNs)
            extra = (Math.round((double) gameIntervalNs / periodNs) - 1) * periodNs;
        return Math.max(MIN_TARGET_NS, windowNs + extra - MARGIN_NS);
    }

    // From the game's main thread through JNI, once per frame (FrameDeadlineHint.cs):
    // the CPU and GPU time the previous frame took.
    static void report(long workNanos)
    {
        if (!s_enabled || s_failed || workNanos <= 0) return;
        long now = System.nanoTime();
        if (s_lastReportNs != 0)
        {
            long d = now - s_lastReportNs;
            if (d > 2_000_000L && d < 100_000_000L)
                s_intervalNs = s_intervalNs == 0 ? d : (s_intervalNs * 7 + d) / 8;
        }
        s_lastReportNs = now;

        long window = s_windowNs, period = s_periodNs;
        if (window == 0 || period == 0 || s_intervalNs == 0) return;
        long target = target(window, period, s_intervalNs);

        try
        {
            if (s_session == null && !open(target)) return;
            // Only on a real change: each update is a binder call.
            if (Math.abs(target - s_targetNs) > 500_000L)
            {
                s_session.updateTargetWorkDuration(target);
                s_targetNs = target;
            }
            s_session.reportActualWorkDuration(workNanos);
        }
        catch (RuntimeException e)
        {
            Log.w(TAG, "performance hint failed; giving up", e);
            s_failed = true;
            return;
        }

        s_workSum += workNanos;
        s_workCount++;
        if (workNanos > s_workMax) s_workMax = workNanos;
        if (now >= s_nextLogNs)
        {
            Log.i(TAG, String.format("target %.1f ms (deadline window %.1f, refresh %.2f, game frame %.2f);"
                    + " work avg %.1f max %.1f ms over %d frames",
                s_targetNs / 1e6, window / 1e6, period / 1e6, s_intervalNs / 1e6,
                s_workCount > 0 ? s_workSum / 1e6 / s_workCount : 0, s_workMax / 1e6, s_workCount));
            s_workSum = s_workMax = 0;
            s_workCount = 0;
            s_nextLogNs = now + LOG_EVERY_NS;
        }
    }

    private static boolean open(long target)
    {
        PerformanceHintManager manager = s_context.getSystemService(PerformanceHintManager.class);
        int[] tids = gameThreads();
        if (manager == null || tids.length == 0)
        {
            Log.w(TAG, "no performance hint service or no game threads; not hinting");
            s_failed = true;
            return false;
        }
        s_session = manager.createHintSession(tids, target);
        if (s_session == null)
        {
            Log.w(TAG, "performance hints not supported on this device");
            s_failed = true;
            return false;
        }
        s_targetNs = target;
        Log.i(TAG, "hint session for " + tids.length + " thread(s), target " + target / 1_000_000.0 + " ms");
        return true;
    }

    // The game's main thread (the caller) and Unity's render thread, by the
    // names Unity gives them.
    private static int[] gameThreads()
    {
        List<Integer> tids = new ArrayList<>();
        tids.add(Process.myTid());
        File[] tasks = new File("/proc/self/task").listFiles();
        if (tasks != null)
        {
            for (File task : tasks)
            {
                try
                {
                    String name = new String(Files.readAllBytes(new File(task, "comm").toPath())).trim();
                    int tid = Integer.parseInt(task.getName());
                    if (name.equals("UnityGfxDeviceW") && !tids.contains(tid)) tids.add(tid);
                }
                catch (Exception ignored) { }
            }
        }
        int[] out = new int[tids.size()];
        for (int i = 0; i < out.length; i++) out[i] = tids.get(i);
        return out;
    }
}
