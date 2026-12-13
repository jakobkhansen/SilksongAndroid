// TapLatch -- a gamepad press or release always lasts at least one frame.
//
// The game reads the pad through InControl's NewUnityInputDevice, which asks
// the Input System once per frame whether each button IS pressed
// (ButtonControl.isPressed). The Input System runs in its default Dynamic
// Update mode: every event queued since the last frame is applied in one batch
// just before Update. So a tap that goes down AND up between two frames is
// applied as two events in the same batch, the button reads released by the
// time anyone asks, and the press is gone. Unity documents exactly this for
// polling ("doesn't detect multiple discrete on/off events that happen in a
// single frame"); on device a tap is lost with probability 1 - hold/frame:
// 8 of 10 taps at 4 ms, 5 of 10 at 8 ms, none from 16 ms at 60 fps. The AYN
// Thor's pad reports on an 8 ms grid, so such taps happen in real play. The
// same thing in reverse merges a quick release-and-repress into one long hold.
//
// The fix is the event-driven read the same documentation recommends. Every
// state event for a gamepad is inspected before it is applied, and when a
// button ends the frame's input processing where the game last saw it but
// changed in between, the change is shown for one frame: InputState.Change sets
// it to the opposite state after the update, and the first update of the next
// frame puts back what the pad actually reports before any new events are
// applied. A tap therefore reads pressed for exactly one frame and a quick
// re-press reads released for exactly one frame.
//
// Per frame, not per update: on device a lost tap's press and release arrive
// on the same frame but can be processed in two separate Input System updates,
// and only the state after both is what the game polls.
//
// Nothing is delayed, except an edge on the frame right after one that was
// kept: that frame still shows the kept state, so the new edge shows one frame
// later. A second quick tap right after a rescued one is therefore a second
// press instead of merging into the first.
//
// Digital buttons -- the face buttons, shoulders, stick clicks, start and
// select -- the d-pad, and the triggers' clicks (see TriggerClick).
//
// The d-pad is usually a pair of hat axes on Android (AXIS_HAT_X / _Y, one
// float each for left/right and up/down), not four bits. A direction is read
// through its own control like a button, but shown by writing the hat axis
// itself: -1 or +1 for the direction, or the opposite direction's state on
// that axis, or 0. A pad that reports its d-pad as keys is handled like any
// other button.
//
// The triggers are axes too, but a trigger is tracked by its click alone and
// written fully pulled or released, which is what TriggerClick makes the click
// read as anyway; its analog travel is never second-guessed, so a pull that
// wobbles around a threshold is not turned into extra presses.
//
// Off switch, read once per launch, for A/B testing without a rebuild:
//
//     adb shell touch /sdcard/Android/data/com.jakobkhansen.silksong/files/tap_latch_off
//     adb shell rm    /sdcard/Android/data/com.jakobkhansen.silksong/files/tap_latch_off
//
// Each rescued tap is logged as "[TapLatch] ...".

#if UNITY_ANDROID && !UNITY_EDITOR
using System;
using System.Collections.Generic;
using System.IO;
using UnityEngine;
using UnityEngine.InputSystem;
using UnityEngine.InputSystem.Controls;
using UnityEngine.InputSystem.LowLevel;

public static class TapLatch
{
    const string Tag = "[TapLatch] ";
    const string OFF_FILE = "tap_latch_off";

    sealed class Button
    {
        public ButtonControl Control;
        // For a trigger, the key code of its click; -1 for a button.
        public int ClickKey = -1;
        // For a d-pad direction on a hat axis: the value that means pressed
        // (-1 or +1), and the opposite direction on the same axis.
        public float HatSign;
        public Button Opposite;
        // What the pad last reported, from the events themselves.
        public bool Physical;
        // What the game saw on the previous frame.
        public bool AtStart;
        // How many times the pad reported a change during this update.
        public int Changes;
        // Showing ForcedTo, the opposite of Physical, for one frame.
        public bool Forced;
        public bool ForcedTo;
    }

    static readonly Dictionary<int, Button[]> s_Pads = new Dictionary<int, Button[]>();
    // The frame the bookkeeping was last reset for. The Input System can run
    // more than one update in a frame, and a tap's press and release can land
    // in two of them, so "since the game last looked" means since the previous
    // frame, not since the previous update.
    static int s_Frame = -1;

    [RuntimeInitializeOnLoadMethod(RuntimeInitializeLoadType.BeforeSceneLoad)]
    static void Bootstrap()
    {
        if (File.Exists(Path.Combine(Application.persistentDataPath, OFF_FILE)))
        {
            Debug.Log(Tag + "off (" + OFF_FILE + " present)");
            return;
        }
        InputSystem.onBeforeUpdate += BeforeUpdate;
        InputSystem.onEvent += (eventPtr, device) => OnEvent(eventPtr, device);
        InputSystem.onAfterUpdate += AfterUpdate;
        Debug.Log(Tag + "on");
    }

    static Button[] Track(Gamepad pad)
    {
        ButtonControl[] controls =
        {
            pad.buttonSouth, pad.buttonEast, pad.buttonWest, pad.buttonNorth,
            pad.leftShoulder, pad.rightShoulder, pad.leftStickButton, pad.rightStickButton,
            pad.startButton, pad.selectButton,
        };
        var buttons = new List<Button>(controls.Length);
        foreach (ButtonControl c in controls)
        {
            if (c == null) continue;
            buttons.Add(new Button { Control = c, Physical = c.isPressed });
        }
        if (TriggerClick.Applies(pad))
        {
            if (pad.leftTrigger != null)
                buttons.Add(new Button { Control = pad.leftTrigger, ClickKey = TriggerClick.LeftKey,
                                         Physical = TriggerClick.IsClickDown(pad, TriggerClick.LeftKey) });
            if (pad.rightTrigger != null)
                buttons.Add(new Button { Control = pad.rightTrigger, ClickKey = TriggerClick.RightKey,
                                         Physical = TriggerClick.IsClickDown(pad, TriggerClick.RightKey) });
        }
        if (pad.dpad != null)
        {
            TrackDpad(buttons, pad.dpad.left, pad.dpad.right);
            TrackDpad(buttons, pad.dpad.up, pad.dpad.down);
        }
        Debug.Log(Tag + "tracking " + buttons.Count + " buttons on '" + pad.displayName + "' (" + pad.layout + ")");
        return buttons.ToArray();
    }

    // One axis of the d-pad: the negative direction (left / up) and the
    // positive one (right / down). Bits are plain buttons; a shared float is a
    // hat axis; anything else is left alone.
    static void TrackDpad(List<Button> buttons, ButtonControl negative, ButtonControl positive)
    {
        if (negative == null || positive == null) return;
        if (negative.stateBlock.sizeInBits == 1 && positive.stateBlock.sizeInBits == 1)
        {
            buttons.Add(new Button { Control = negative, Physical = negative.isPressed });
            buttons.Add(new Button { Control = positive, Physical = positive.isPressed });
            return;
        }
        if (negative.stateBlock.format != InputStateBlock.FormatFloat
            || positive.stateBlock.format != InputStateBlock.FormatFloat
            || negative.stateBlock.byteOffset != positive.stateBlock.byteOffset) return;
        var n = new Button { Control = negative, HatSign = -1f, Physical = negative.isPressed };
        var p = new Button { Control = positive, HatSign = 1f, Physical = positive.isPressed };
        n.Opposite = p;
        p.Opposite = n;
        buttons.Add(n);
        buttons.Add(p);
    }

    // At the first update of a frame, before its events: undo last frame's
    // forced state, then note what the game has seen so far.
    static void BeforeUpdate()
    {
        if (InputState.currentUpdateType != InputUpdateType.Dynamic) return;
        if (Time.frameCount == s_Frame) return;
        s_Frame = Time.frameCount;
        try
        {
            var pads = Gamepad.all;
            for (int i = 0; i < pads.Count; i++)
            {
                Gamepad pad = pads[i];
                if (!s_Pads.TryGetValue(pad.deviceId, out Button[] buttons))
                    s_Pads[pad.deviceId] = buttons = Track(pad);

                foreach (Button b in buttons)
                {
                    // The game saw the forced state last frame, not Physical.
                    b.AtStart = b.Forced ? b.ForcedTo : b.Physical;
                    if (b.Forced)
                    {
                        b.Forced = false;
                        Show(b);
                    }
                    b.Changes = 0;
                }
            }
        }
        catch (Exception e)
        {
            Debug.LogWarning(Tag + e);
        }
    }

    static bool Shown(Button b)
    {
        return b.Forced ? b.ForcedTo : b.Physical;
    }

    // Writes what the button should read now into the device.
    static void Show(Button b)
    {
        if (b.Opposite == null)
        {
            Set(b.Control, Shown(b));
            return;
        }
        float hat = Shown(b) ? b.HatSign : Shown(b.Opposite) ? b.Opposite.HatSign : 0f;
        SetFloat(b.Control, hat);
    }

    // Android packs a gamepad's buttons into a bitfield, and InputState.Change
    // refuses to write a single bit ("Cannot change state of bitfield
    // control"). So the whole device state is copied into an event, the one
    // button is written into that, and the event is applied as a state change.
    static void Set(ButtonControl control, bool pressed)
    {
        InputDevice device = control.device;
        using (StateEvent.From(device, out InputEventPtr eventPtr))
        {
            control.WriteValueIntoEvent(pressed ? 1f : 0f, eventPtr);
            InputState.Change(device, eventPtr);
        }
    }

    // The same for a hat axis, written raw: the d-pad direction controls on it
    // carry clamp and invert processors, so writing through one of them would
    // not give the axis value back.
    static unsafe void SetFloat(InputControl control, float value)
    {
        InputDevice device = control.device;
        using (StateEvent.From(device, out InputEventPtr eventPtr))
        {
            StateEvent* e = StateEvent.From(eventPtr);
            byte* state = (byte*)e->state;
            *(float*)(state + (control.stateBlock.byteOffset - device.stateBlock.byteOffset)) = value;
            InputState.Change(device, eventPtr);
        }
    }

    static void OnEvent(InputEventPtr eventPtr, InputDevice device)
    {
        if (!(device is Gamepad)) return;
        if (!eventPtr.IsA<StateEvent>() && !eventPtr.IsA<DeltaStateEvent>()) return;
        if (!s_Pads.TryGetValue(device.deviceId, out Button[] buttons)) return;

        foreach (Button b in buttons)
        {
            bool pressed;
            if (b.ClickKey >= 0)
            {
                if (!TriggerClick.IsClickDown(eventPtr, b.ClickKey, out pressed)) continue;
            }
            else
            {
                // False when the event does not carry this control (a delta
                // event for some other part of the state).
                if (!b.Control.ReadValueFromEvent(eventPtr, out float value)) continue;
                pressed = b.Control.IsValueConsideredPressed(value);
            }
            if (pressed == b.Physical) continue;
            b.Physical = pressed;
            b.Changes++;
        }
    }

    // After each update: a button that changed this frame and is back where the
    // game last saw it would show the game nothing, so show it the change for
    // this one frame.
    static void AfterUpdate()
    {
        if (InputState.currentUpdateType != InputUpdateType.Dynamic) return;
        try
        {
            foreach (Button[] buttons in s_Pads.Values)
            {
                foreach (Button b in buttons)
                {
                    if (b.Forced || b.Changes == 0 || b.Physical != b.AtStart) continue;
                    b.Forced = true;
                    b.ForcedTo = !b.AtStart;
                    Show(b);
                    Debug.Log(Tag + (b.AtStart ? "re-press" : "tap") + " on " + b.Control.name
                              + " kept for one frame (" + b.Changes + " changes)  frame=" + Time.frameCount);
                }
            }
        }
        catch (Exception e)
        {
            Debug.LogWarning(Tag + e);
        }
    }
}
#endif
