package dev.silksong.shell;

import android.app.Activity;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;
import android.view.Choreographer;
import android.view.Surface;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;

import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.List;

// Direct present: show the game's newest frame at every refresh (issue #17).
//
// Every game surface on Android 12+ goes through a BLASTBufferQueue, and its
// layer has back-pressure: while one frame is waiting, SurfaceFlinger will not
// take a newer one, and frames are shown strictly in order, one per refresh.
// A frame that gets ahead -- during loading, after a hitch -- stays ahead for
// the rest of the session. At 60 Hz that put a press on screen at 60 ms, or
// 76-82 ms once a second frame was stuck and the swapchain was full as well.
//
// Back-pressure only applies to buffers that carry no timestamp. So every
// vsync this stamps each of the game's surfaces -- the main screen and, on a
// dual-screen device, Unity's Presentation -- with that vsync's time, which is
// always in the past by the time the frame is presented and so constrains
// nothing. SurfaceFlinger then latches the newest frame at each refresh and no
// queue can form: 42-45 ms at 60 Hz, measured on an AYN Thor.
//
// The cost is that nothing absorbs a slow frame any more: one that misses a
// refresh is shown a refresh late instead of hiding behind a queued one. Hence
// the launcher setting, which defaults on and is read once per launch.
//
// The stamping runs on its own thread with its own Choreographer. On the main
// thread it delayed the game's button events, which Android delivers there:
// that thread is otherwise idle in this app, and a vsync callback on it took
// up to 6 ms. Only finding the surfaces touches views, so only that stays on
// the main thread, twice a second.
final class DirectPresent implements Choreographer.FrameCallback
{
    private static final String TAG = "SilksongDirectPresent";
    private static final String SETTINGS = "game-settings.txt";
    private static final String KEY = "direct_present";
    // Unity creates the second screen's Presentation late and recreates
    // surfaces on resume, so the list of surfaces is refreshed this often.
    private static final long RESCAN_MS = 500;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Handler worker;
    private final List<SurfaceView> views = new ArrayList<>();
    private volatile Surface[] targets = new Surface[0];
    private volatile boolean running;

    private final Runnable rescanner = new Runnable()
    {
        @Override public void run()
        {
            if (!running) return;
            rescan();
            main.postDelayed(this, RESCAN_MS);
        }
    };

    private static native boolean nativeInit();
    private static native int nativeStamp(Surface surface, long nanos);

    private DirectPresent()
    {
        HandlerThread thread = new HandlerThread("DirectPresent");
        thread.start();
        worker = new Handler(thread.getLooper());
    }

    /** Null when the setting is off or the platform cannot do it. */
    static DirectPresent create(Activity activity)
    {
        if (!enabledInSettings(activity))
        {
            Log.i(TAG, "off (launcher setting)");
            return null;
        }
        // The native call is exported from Android 11, and the back-pressure
        // it works around only exists from Android 12.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S)
        {
            Log.i(TAG, "not needed before Android 12");
            return null;
        }
        try
        {
            System.loadLibrary("directpresent");
            if (!nativeInit()) return null;
        }
        catch (UnsatisfiedLinkError e)
        {
            Log.w(TAG, "native helper unavailable", e);
            return null;
        }
        Log.i(TAG, "on");
        FrameDeadline.enable(activity);
        return new DirectPresent();
    }

    // On Android 13+ the per-refresh callback is a vsync callback, which also
    // carries the system's deadline for the frame -- see FrameDeadline. Typed
    // Object so that nothing on older versions has to resolve the class.
    private final Object vsync = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ? new Vsync() : null;

    private final class Vsync implements Choreographer.VsyncCallback
    {
        @Override public void onVsync(Choreographer.FrameData data)
        {
            if (!running) return;
            long frameTime = data.getFrameTimeNanos();
            FrameDeadline.onVsync(frameTime, data.getPreferredFrameTimeline().getDeadlineNanos());
            stamp(frameTime);
            Choreographer.getInstance().postVsyncCallback(this);
        }
    }

    // Both on the main thread. The worker's queue keeps the add and remove of
    // its frame callback in the order these were called.
    void onResume()
    {
        if (running) return;
        running = true;
        rescanner.run();
        worker.post(() -> {
            if (vsync != null) Choreographer.getInstance().postVsyncCallback((Choreographer.VsyncCallback) vsync);
            else Choreographer.getInstance().postFrameCallback(this);
        });
    }

    void onPause()
    {
        running = false;
        main.removeCallbacks(rescanner);
        worker.post(() -> {
            if (vsync != null) Choreographer.getInstance().removeVsyncCallback((Choreographer.VsyncCallback) vsync);
            else Choreographer.getInstance().removeFrameCallback(this);
        });
        views.clear();
        targets = new Surface[0];
    }

    // On the worker thread.
    @Override public void doFrame(long frameTimeNanos)
    {
        if (!running) return;
        stamp(frameTimeNanos);
        Choreographer.getInstance().postFrameCallback(this);
    }

    private void stamp(long frameTimeNanos)
    {
        for (Surface surface : targets)
            if (surface.isValid()) nativeStamp(surface, frameTimeNanos);
    }

    private void rescan()
    {
        int before = views.size();
        views.clear();
        for (View root : WindowInspector.getGlobalWindowViews())
            if (root.isAttachedToWindow()) collect(root);
        List<Surface> surfaces = new ArrayList<>();
        for (SurfaceView view : views)
        {
            Surface surface = view.getHolder().getSurface();
            if (surface != null) surfaces.add(surface);
        }
        targets = surfaces.toArray(new Surface[0]);
        if (views.size() != before) Log.i(TAG, "stamping " + views.size() + " surface(s)");
    }

    private void collect(View view)
    {
        if (view instanceof SurfaceView) views.add((SurfaceView) view);
        if (!(view instanceof ViewGroup)) return;
        ViewGroup group = (ViewGroup) view;
        for (int i = 0; i < group.getChildCount(); i++) collect(group.getChildAt(i));
    }

    // The launcher writes game-settings.txt before every launch (SettingsStore
    // .exportForGame). A file from before this setting existed has no line for
    // it, and that reads as the default: on.
    private static boolean enabledInSettings(Activity activity)
    {
        File dir = activity.getExternalFilesDir(null);
        File file = dir == null ? null : new File(dir, SETTINGS);
        if (file == null || !file.isFile()) return true;
        try (FileInputStream in = new FileInputStream(file))
        {
            byte[] bytes = new byte[(int) Math.min(file.length(), 16384)];
            int n = in.read(bytes);
            for (String line : new String(bytes, 0, Math.max(n, 0), "UTF-8").split("\n"))
            {
                int eq = line.indexOf('=');
                if (eq > 0 && line.substring(0, eq).trim().equals(KEY))
                    return !line.substring(eq + 1).trim().equalsIgnoreCase("false");
            }
        }
        catch (Exception e)
        {
            Log.w(TAG, "could not read " + file, e);
        }
        return true;
    }
}
