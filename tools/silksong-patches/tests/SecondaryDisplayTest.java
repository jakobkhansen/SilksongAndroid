package dev.silksong.shell;

public final class SecondaryDisplayTest
{
    private static int assertions;

    private static void check(boolean value, String message)
    {
        assertions++;
        if (!value) throw new AssertionError(message);
    }

    public static void main(String[] args)
    {
        SecondaryDisplay.TouchBuffer buffer = new SecondaryDisplay.TouchBuffer();
        buffer.setSurface(1240, 1080, true);
        buffer.offer(7, 0, 0.25, 0.1, 4000000001L);
        buffer.offer(7, 3, 0.25, 0.1, 4000000010L);
        double[] frame = buffer.drain();
        check(frame.length == 14, "Complete down/up must survive between frames");
        check(frame[1] == 1240 && frame[2] == 1080 && frame[3] == 1, "Missing surface bounds");
        check(frame[4] == 7 && frame[5] == 0 && frame[9] == 7 && frame[10] == 3, "Lost pointer order");
        check(frame[6] == 0.25 && frame[7] == 0.1, "Changed surface-local coordinates");
        check(frame[8] == 4000000001L, "Long device uptime lost timestamp precision");
        check(buffer.drain().length == 4, "Events were replayed");

        double generation = frame[0];
        buffer.offer(1, 0, 0.5, 0.5, 10);
        buffer.setSurface(1240, 1080, false);
        buffer.offer(1, 3, 0.5, 0.5, 20);
        frame = buffer.drain();
        check(frame[0] > generation && frame[3] == 0 && frame.length == 4,
            "Backgrounding must cancel pending input");
        buffer.setSurface(1240, 1080, true);
        check(buffer.drain()[3] == 1, "Surface did not resume");

        buffer.offer(1, 0, 0.5, 0.5, 30);
        generation = buffer.drain()[0];
        buffer.setSurface(1240, 969, true);
        frame = buffer.drain();
        check(frame[0] > generation && frame[2] == 969 && frame.length == 4,
            "Resize must start a fresh gesture generation");

        for (int i = 0; i < SecondaryDisplay.TouchBuffer.CAPACITY; i++)
            check(buffer.offer(1, 1, 0.5, 0.5, i), "Queue overflowed early");
        check(!buffer.offer(1, 1, 0.5, 0.5, 999), "Overflow must be reported");
        frame = buffer.drain();
        check(frame.length == 4, "Overflow must cancel rather than replay a partial gesture");

        buffer.setSurface(0, 0, true);
        buffer.offer(1, 0, 0, 0, 0);
        frame = buffer.drain();
        check(frame[3] == 0 && frame.length == 4, "An unmeasured surface accepted a touch");
        System.out.println("Secondary display touch buffer: " + assertions + " assertions passed");

        checkInputForwarding();
        checkControllerRepeats();
        checkFrameDeadline();
    }

    // Windows as Choreographer reports them on the AYN Thor: the app's share
    // of the frame pipeline, 16.67 ms at 60 Hz and 13.67 ms at 120 Hz.
    private static void checkFrameDeadline()
    {
        int before = assertions;
        final long ms = 1_000_000L;
        final long p60 = 16_666_667L, p120 = 8_333_333L;
        long margin = FrameDeadline.MARGIN_NS;

        check(FrameDeadline.target(16_666_667L, p60, p60) == 16_666_667L - margin,
            "60 fps on 60 Hz must aim at the next deadline");
        check(FrameDeadline.target(13_666_667L, p120, p120) == 13_666_667L - margin,
            "120 fps on 120 Hz must aim at the next deadline");
        check(FrameDeadline.target(13_666_667L, p120, p60) == 13_666_667L + p120 - margin,
            "60 fps on 120 Hz must get the extra refresh it spans");
        check(FrameDeadline.target(13_666_667L, p120, 17_100_000L) == 13_666_667L + p120 - margin,
            "A slightly long frame interval must still round to whole refreshes");
        check(FrameDeadline.target(3 * ms, p120, p120) == FrameDeadline.MIN_TARGET_NS,
            "The target must never drop below the floor");
        System.out.println("Frame deadline: " + (assertions - before) + " assertions passed");
    }

    // Values as android.view.KeyEvent and InputDevice define them; the stub
    // jar's constants are compile-time, so these are what the shell sees.
    private static void checkControllerRepeats()
    {
        int before = assertions;
        final int down = 0, up = 1;
        final int gamepad = 0x00000401 | 0x00000101; // SOURCE_GAMEPAD | SOURCE_KEYBOARD, as the Thor's pad reports
        final int keyboard = 0x00000101;
        final int buttonA = 96, buttonR2 = 105, keyA = 29, dpadUp = 19;

        check(PlayerActivity.isControllerRepeat(down, 1, gamepad, buttonA), "A controller repeat must be dropped");
        check(PlayerActivity.isControllerRepeat(down, 7, keyboard, buttonR2),
            "A gamepad button's repeat must be dropped whatever source it claims");
        check(PlayerActivity.isControllerRepeat(down, 3, gamepad, dpadUp), "A pad's d-pad repeat must be dropped");
        check(!PlayerActivity.isControllerRepeat(down, 0, gamepad, buttonA), "The press itself must reach the game");
        check(!PlayerActivity.isControllerRepeat(up, 0, gamepad, buttonA), "The release must reach the game");
        check(!PlayerActivity.isControllerRepeat(down, 4, keyboard, keyA), "A keyboard's repeats must be kept");
        System.out.println("Controller key repeats: " + (assertions - before) + " assertions passed");
    }

    // Records which callback each Window.Callback method reached. Only the
    // method name matters; the arguments are never inspected.
    private static android.view.Window.Callback recorder(java.util.List<String> calls, String who)
    {
        return (android.view.Window.Callback) java.lang.reflect.Proxy.newProxyInstance(
            SecondaryDisplayTest.class.getClassLoader(),
            new Class<?>[] { android.view.Window.Callback.class },
            (proxy, method, args) -> {
                calls.add(who + "." + method.getName());
                return method.getReturnType() == boolean.class ? Boolean.TRUE : null;
            });
    }

    private static void checkInputForwarding()
    {
        int before = assertions;
        java.util.List<String> calls = new java.util.ArrayList<>();
        android.view.Window.Callback dialog = recorder(calls, "dialog");
        android.view.Window.Callback wrapped =
            SecondaryDisplay.InputForwarder.wrap(dialog, recorder(calls, "game"));

        check(wrapped.dispatchKeyEvent(null), "Key result was lost");
        check(calls.equals(java.util.List.of("game.dispatchKeyEvent")),
            "A gamepad key on the secondary window must reach the game: " + calls);

        calls.clear();
        wrapped.dispatchTouchEvent(null);
        wrapped.onWindowFocusChanged(true);
        check(calls.equals(java.util.List.of("dialog.dispatchTouchEvent", "dialog.onWindowFocusChanged")),
            "Touch and window events must stay with the secondary window: " + calls);

        check(SecondaryDisplay.InputForwarder.isInstalled(wrapped) &&
            !SecondaryDisplay.InputForwarder.isInstalled(dialog), "Cannot tell a wrapped window apart");
        System.out.println("Secondary display input forwarding: " + (assertions - before) + " assertions passed");
    }
}
