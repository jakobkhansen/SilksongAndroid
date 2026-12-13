// TriggerClick -- a trigger's digital click counts as a full pull (#17, #61).
//
// Android reports a gamepad trigger twice: as an analog axis (AXIS_BRAKE /
// AXIS_GAS, which is what the Input System's leftTrigger / rightTrigger read)
// and, on most pads, as a key, KEYCODE_BUTTON_L2 / KEYCODE_BUTTON_R2. The game
// only reads the axis, so a trigger that clicks without moving the axis does
// nothing:
//
//   - pads whose ZL / ZR are digital, like the Nintendo Switch Pro Controller,
//     send only the key, so those triggers are dead (#61);
//   - the AYN Thor in its "Digital" trigger mode does the same;
//   - on the Thor's analog triggers a light tap clicks before the axis gets
//     past the game's 20% deadzone, so a quick dash press is lost (#17).
//
// Unity's Android gamepad state (format 'AGC ') keeps a bit for every Android
// key code, including those two, even though no control reads them. Every
// state event for such a pad is rewritten before it is applied: while the
// click is down, the trigger reads fully pulled. That is still one control
// with one value -- the larger of the axis and the click -- so a click plus a
// pull never presses twice: the value only drops below the game's threshold
// once both the click and the axis are released.
//
// TapLatch keeps a click shorter than a frame for one frame, the same as a
// button; it reads the click through IsClickDown.

#if UNITY_ANDROID && !UNITY_EDITOR
using System;
using UnityEngine;
using UnityEngine.InputSystem;
using UnityEngine.InputSystem.Controls;
using UnityEngine.InputSystem.LowLevel;
using UnityEngine.InputSystem.Utilities;

public static class TriggerClick
{
    const string Tag = "[TriggerClick] ";

    // android.view.KeyEvent.KEYCODE_BUTTON_L2 / _R2, as bit numbers in the
    // state's button bitfield.
    public const int LeftKey = 104;
    public const int RightKey = 105;

    static readonly FourCC s_Format = new FourCC('A', 'G', 'C', ' ');
    static bool s_Logged;

    [RuntimeInitializeOnLoadMethod(RuntimeInitializeLoadType.BeforeSceneLoad)]
    static void Bootstrap()
    {
        InputSystem.onEvent += (eventPtr, device) => OnEvent(eventPtr, device);
        Debug.Log(Tag + "on");
    }

    public static bool Applies(InputDevice device)
    {
        return device is Gamepad && device.stateBlock.format == s_Format;
    }

    static void OnEvent(InputEventPtr eventPtr, InputDevice device)
    {
        if (!Applies(device)) return;
        try
        {
            Rewrite(eventPtr, device);
        }
        catch (Exception e)
        {
            Debug.LogWarning(Tag + e);
        }
    }

    /// <summary>
    /// Pulls the event's triggers fully while their clicks are down. Safe to
    /// call more than once on the same event.
    /// </summary>
    public static void Rewrite(InputEventPtr eventPtr, InputDevice device)
    {
        if (!Applies(device)) return;
        var pad = (Gamepad)device;
        bool left = IsClickDown(eventPtr, LeftKey, out bool l) && l;
        bool right = IsClickDown(eventPtr, RightKey, out bool r) && r;
        if (left) Pull(pad.leftTrigger, eventPtr);
        if (right) Pull(pad.rightTrigger, eventPtr);
        if ((left || right) && !s_Logged)
        {
            s_Logged = true;
            Debug.Log(Tag + "click seen on '" + device.displayName + "' (" + device.layout + ")");
        }
    }

    static void Pull(ButtonControl trigger, InputEventPtr eventPtr)
    {
        if (trigger == null) return;
        if (trigger.ReadValueFromEvent(eventPtr, out float value) && value >= 1f) return;
        trigger.WriteValueIntoEvent(1f, eventPtr);
    }

    /// <summary>
    /// Whether the event carries the key's bit, and if so whether it is down.
    /// A delta event may cover only part of the state.
    /// </summary>
    public static unsafe bool IsClickDown(InputEventPtr eventPtr, int key, out bool down)
    {
        down = false;
        byte* state;
        uint offset, size;
        if (eventPtr.IsA<StateEvent>())
        {
            StateEvent* e = StateEvent.From(eventPtr);
            if (e->stateFormat != s_Format) return false;
            state = (byte*)e->state;
            offset = 0;
            size = e->stateSizeInBytes;
        }
        else if (eventPtr.IsA<DeltaStateEvent>())
        {
            DeltaStateEvent* e = DeltaStateEvent.From(eventPtr);
            if (e->stateFormat != s_Format) return false;
            state = (byte*)e->deltaState;
            offset = e->stateOffset;
            size = e->deltaStateSizeInBytes;
        }
        else return false;

        uint at = (uint)key / 8;
        if (at < offset || at >= offset + size) return false;
        down = (state[at - offset] & (1 << (key % 8))) != 0;
        return true;
    }

    /// <summary>Whether the key's bit is down in the device's current state.</summary>
    public static bool IsClickDown(InputDevice device, int key)
    {
        using (StateEvent.From(device, out InputEventPtr eventPtr))
            return IsClickDown(eventPtr, key, out bool down) && down;
    }
}
#endif
