package dev.silksong.shell;

import android.os.Build;
import android.os.CombinedVibration;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.VibratorManager;
import android.util.Log;
import android.view.InputDevice;
import android.view.InputEvent;
import java.util.Arrays;

final class PadRumble
{
    private static final String TAG = "SilksongPadRumble";
    private static final long EFFECT_MS = 5000;
    private static final long RESEND_MS = 2000;

    private int deviceId = -1;
    private boolean active = true;
    private VibratorManager manager;
    private int[] ids = new int[0];
    private boolean playing;
    private int lastStrong;
    private int lastWeak;
    private long lastSentMs;

    synchronized void setActive(boolean value)
    {
        active = value;
        if (!active) stop();
    }

    private void stop()
    {
        if (!playing) return;
        playing = false;
        lastStrong = 0;
        lastWeak = 0;
        lastSentMs = 0;
        try { if (manager != null) manager.cancel(); }
        catch (RuntimeException e) { Log.w(TAG, "Cannot stop disconnected controller", e); }
    }

    synchronized void notice(InputEvent event)
    {
        int source = event.getSource();
        boolean pad = (source & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
            || (source & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
        if (!pad || event.getDeviceId() == deviceId) return;
        stop();
        manager = null;
        ids = new int[0];
        deviceId = event.getDeviceId();
        if (Build.VERSION.SDK_INT < 31) return;
        try
        {
            InputDevice device = InputDevice.getDevice(deviceId);
            if (device == null) { deviceId = -1; return; }
            VibratorManager vm = device.getVibratorManager();
            int[] found = vm.getVibratorIds();
            Arrays.sort(found);
            if (found.length == 0)
            {
                Log.i(TAG, "'" + device.getName() + "' has no motors Android can drive");
                return;
            }
            manager = vm;
            ids = found;
            Log.i(TAG, "Rumble on '" + device.getName() + "': " + found.length + " motor(s) " + Arrays.toString(found));
        }
        catch (RuntimeException e)
        {
            Log.w(TAG, "Cannot query controller motors", e);
        }
    }

    synchronized boolean play(float large, float small)
    {
        VibratorManager vm = manager;
        int[] motors = ids;
        if (vm == null || motors.length == 0) return false;
        if (!active) return true;
        try
        {
            int strong = amplitude(small), weak = amplitude(large);
            if (strong == 0 && weak == 0)
            {
                stop();
                return true;
            }
            long now = SystemClock.elapsedRealtime();
            if (playing && strong == lastStrong && weak == lastWeak && (now - lastSentMs) < RESEND_MS)
            {
                return true;
            }
            if (InputDevice.getDevice(deviceId) == null)
            {
                stop();
                manager = null;
                ids = new int[0];
                deviceId = -1;
                return false;
            }
            CombinedVibration.ParallelCombination all = CombinedVibration.startParallel();
            if (motors.length >= 2)
            {
                if (strong > 0) all.addVibrator(motors[0], effect(strong));
                if (weak > 0) all.addVibrator(motors[1], effect(weak));
            }
            else
            {
                all.addVibrator(motors[0], effect(Math.max(strong, weak)));
            }
            vm.vibrate(all.combine());
            playing = true;
            lastStrong = strong;
            lastWeak = weak;
            lastSentMs = now;
            return true;
        }
        catch (RuntimeException e)
        {
            Log.w(TAG, "Controller rumble failed; using the handset", e);
            stop();
            manager = null;
            ids = new int[0];
            return false;
        }
    }

    private static int amplitude(float v)
    {
        if (v < 0.02f) return 0;
        return Math.max(1, Math.min(255, Math.round(v * 255f)));
    }

    private static VibrationEffect effect(int amplitude)
    {
        return VibrationEffect.createOneShot(EFFECT_MS, amplitude);
    }
}
