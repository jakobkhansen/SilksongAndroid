// TapLatch -- zero-stall Android gamepad buttons and sub-frame tap preservation.
//
// The game reads the pad through InControl's NewUnityInputDevice, which polls
// ButtonControl.isPressed once per frame after the Input System's Dynamic
// update. Two distinct mechanisms drop or stretch button inputs on Android
// handhelds such as the AYN Thor:
//
//   1. Sub-frame taps and release-represses. A press-and-release (or release-
//      and-repress while held) that completes between two rendered frames lands
//      in the same Dynamic batch and leaves isPressed back where it started by
//      the time InControl polls.
//
//   2. AndroidGamepad ('AGC') button-release stalls under stick movement.
//      Captured on an AYN Thor at 120 fps with InputProbe (edges=1 legacy=1
//      isevents=1): while 125 Hz analog-stick MotionEvents stream in, Unity 6's
//      Android Input System backend can keep a released digital button bit high
//      for up to 20 frames (167 ms). In one trace, Jump (buttonEast) was
//      physically released for 59 ms (7 frames) and pressed again for 253 ms
//      (30 frames), yet AndroidGamepad held buttonEast pressed across the
//      entire gap and swallowed the second jump; on Attack (buttonWest), the
//      same stall stretches a tap toward a charge slash.
//
//      On the very same frames, Unity's native C++ Legacy Input Manager
//      (EarlyUpdate.UpdateInputManager -> ProcessJoystickEvent, using
//      libunity.so's s_GenricKeyMapping table) reported every press and release
//      on KeyCode.JoystickButton0..11 with 0 frames of lag -- the same native
//      input path original Hollow Knight uses on Android without missed jumps.
//
// For every AndroidGameControllerState ('AGC') gamepad (AndroidGamepad,
// XboxOneGamepadAndroid, DualShock4GamepadAndroid), libunity.so maps the exact
// ten Android keycodes used by 'AGC' (A=96, B=97, X=99, Y=100, L1=102, R1=103,
// THUMBL=106, THUMBR=107, START=108, SELECT=109) to JoystickButton offsets
// 0, 1, 2, 3, 4, 5, 8, 9, 10, 11. Sampling Input.GetKey/GetKeyDown/GetKeyUp at
// the end of the Dynamic update and writing any disagreement into the pad via a
// single batched StateEvent gives InControl 0-frame release response while
// guaranteeing at least one frame for sub-frame taps and quick re-presses.
//
// Non-'AGC' gamepads (or a second pad before Android lazily registers its slot
// in Input.GetJoystickNames()) fall back to the Input System event latch, with
// BeforeUpdate recording what the game actually saw after a forced frame
// (!AtStart) rather than Physical so a short second tap is never dropped.
//
// Only digital buttons: the face buttons, shoulders, stick clicks, start and
// select. The d-pad and triggers are axes on Android, and writing a "button"
// on one of those writes the axis under it.
//
// Off switch, read once per launch, for A/B testing without a rebuild:
//
//     adb shell touch /sdcard/Android/data/com.jakobkhansen.silksong/files/tap_latch_off
//     adb shell rm    /sdcard/Android/data/com.jakobkhansen.silksong/files/tap_latch_off
//
// Each rescued sub-frame tap or re-press is logged as "[TapLatch] ...".

#if UNITY_ANDROID && !UNITY_EDITOR
using System;
using System.Collections.Generic;
using System.IO;
using UnityEngine;
#if ENABLE_INPUT_SYSTEM
using UnityEngine.InputSystem;
using UnityEngine.InputSystem.Controls;
using UnityEngine.InputSystem.LowLevel;
using UnityEngine.InputSystem.Utilities;
#endif

public static class TapLatch
{
    const string Tag = "[TapLatch] ";
    const string OFF_FILE = "tap_latch_off";
    const float FlushGapSeconds = 0.25f;

    // Offsets from a joystick's base KeyCode (JoystickButton0 or JoystickNButton0)
    // matching AndroidGameControllerState bits 96, 97, 99, 100, 102, 103, 106..109.
    public static readonly int[] AndroidButtonOffsets = { 0, 1, 2, 3, 4, 5, 8, 9, 10, 11 };

    public enum RescueKind : byte
    {
        None = 0,
        Tap = 1,
        Repress = 2,
    }

    // Per-button state machine driven by UnityEngine.Input (GetKey, GetKeyDown,
    // GetKeyUp). Advances at most once per rendered frame even if the Input
    // System runs multiple Dynamic updates in that frame.
    public struct LegacyButtonLatch
    {
        public bool LastShown;
        public bool PendingPress;
        int _lastFrame;

        public void Init(bool currentlyHeld)
        {
            LastShown = currentlyHeld;
            PendingPress = false;
            _lastFrame = -1;
        }

        public bool Sample(int frame, bool held, bool down, bool up, bool flush, out RescueKind rescued)
        {
            rescued = RescueKind.None;
            if (frame == _lastFrame && !flush)
                return LastShown;
            _lastFrame = frame;

            if (flush)
            {
                PendingPress = false;
                LastShown = held;
                return held;
            }

            if (PendingPress)
            {
                PendingPress = false;
                LastShown = true;
                return true;
            }

            if (!LastShown)
            {
                if (held || down)
                {
                    if (!held && down)
                        rescued = RescueKind.Tap;
                    LastShown = true;
                    return true;
                }
                return false;
            }

            // LastShown == true. InputManager::SetKeyState only sets GetKeyDown
            // on a physical false -> true transition (ignoring key auto-repeat),
            // so down == true here implies the button was released since the
            // last shown press (either earlier this frame or at the tail of a
            // rescued sub-frame tap on the previous frame).
            if (!held || up || down)
            {
                if (down)
                {
                    PendingPress = true;
                    rescued = RescueKind.Repress;
                }
                LastShown = false;
                return false;
            }

            return true;
        }
    }

    // Fallback state machine driven by InputSystem.onEvent for non-'AGC' pads.
    public struct EventButtonLatch
    {
        public bool Physical;
        public bool AtStart;
        public int Changes;
        public bool Forced;

        public void Init(bool currentlyPressed)
        {
            Physical = currentlyPressed;
            AtStart = currentlyPressed;
            Changes = 0;
            Forced = false;
        }

        public bool BeginFrame(out bool restoreValue)
        {
            bool wasForced = Forced;
            if (wasForced)
            {
                Forced = false;
                // AfterUpdate showed !AtStart on the previous frame; recording
                // Physical here would forget that forced state and drop a short
                // re-press whose release arrives during this frame.
                AtStart = !AtStart;
            }
            else
            {
                AtStart = Physical;
            }
            Changes = 0;
            restoreValue = Physical;
            return wasForced;
        }

        public void OnEvent(bool pressed)
        {
            if (pressed == Physical) return;
            Physical = pressed;
            Changes++;
        }

        public bool EndUpdate(out bool forcedValue, out RescueKind rescued)
        {
            if (Forced || Changes == 0 || Physical != AtStart)
            {
                forcedValue = Physical;
                rescued = RescueKind.None;
                return false;
            }
            Forced = true;
            forcedValue = !AtStart;
            rescued = AtStart ? RescueKind.Repress : RescueKind.Tap;
            return true;
        }
    }

    // Resolves each active gamepad to its Legacy Input Manager base KeyCode.
    // With a single pad attached, KeyCode.JoystickButton0 is unambiguous from
    // boot (before Android lazily populates Input.GetJoystickNames() on the
    // first event) and ignores non-gamepad entries such as virtual mice. With
    // multiple pads attached (e.g. an external Bluetooth controller alongside
    // the handheld's built-in pad), each pad gets its dedicated 1-based slot
    // (Joystick1Button0..Joystick8Button0) or KeyCode.None while still idle so
    // button presses never mirror across devices.
    public static void ResolveLegacyBaseKeys(IList<string> padDisplayNames, IList<string> joystickNames, KeyCode[] results)
    {
        if (padDisplayNames == null) throw new ArgumentNullException(nameof(padDisplayNames));
        if (results == null) throw new ArgumentNullException(nameof(results));
        if (results.Length < padDisplayNames.Count)
            throw new ArgumentException("results array is shorter than padDisplayNames", nameof(results));

        int padCount = padDisplayNames.Count;
        if (padCount == 0) return;

        if (padCount == 1)
        {
            results[0] = KeyCode.JoystickButton0;
            return;
        }

        int slotLimit = joystickNames != null ? Math.Min(joystickNames.Count, 8) : 0;
        int usedSlotsMask = 0;
        for (int i = 0; i < padCount; i++)
        {
            KeyCode matched = KeyCode.None;
            string padName = padDisplayNames[i];
            if (!string.IsNullOrEmpty(padName))
            {
                for (int slot = 0; slot < slotLimit; slot++)
                {
                    if ((usedSlotsMask & (1 << slot)) != 0) continue;
                    string joyName = joystickNames[slot];
                    if (string.IsNullOrEmpty(joyName)) continue;
                    if (string.Equals(joyName, padName, StringComparison.OrdinalIgnoreCase))
                    {
                        usedSlotsMask |= 1 << slot;
                        matched = (KeyCode)((int)KeyCode.Joystick1Button0 + slot * 20);
                        break;
                    }
                }
            }
            results[i] = matched;
        }
    }

#if ENABLE_INPUT_SYSTEM
    static readonly FourCC AgcFormat = new FourCC('A', 'G', 'C');

    sealed class ButtonSlot
    {
        public ButtonControl Control;
        public int Offset;
        public LegacyButtonLatch Legacy;
        public EventButtonLatch Event;
    }

    sealed class PadTracker
    {
        public Gamepad Pad;
        public bool IsAgc;
        public KeyCode BaseKey;
        public ButtonSlot[] Buttons;
    }

    static readonly Dictionary<int, PadTracker> s_Pads = new Dictionary<int, PadTracker>(4);
    static readonly List<string> s_NameScratch = new List<string>(4);
    static KeyCode[] s_KeyScratch = new KeyCode[4];
    static int s_Frame = -1;
    static int s_AfterFrame = -1;
    static int s_LastAgcCount = -1;
    static bool s_SlotsDirty = true;
    static bool s_FlushFrame;
    static float s_LastUnscaledTime;

    [RuntimeInitializeOnLoadMethod(RuntimeInitializeLoadType.BeforeSceneLoad)]
    static void Bootstrap()
    {
        if (File.Exists(Path.Combine(Application.persistentDataPath, OFF_FILE)))
        {
            Debug.Log(Tag + "off (" + OFF_FILE + " present)");
            return;
        }
        s_LastUnscaledTime = Time.unscaledTime;
        InputSystem.onBeforeUpdate += BeforeUpdate;
        InputSystem.onEvent += (eventPtr, device) => OnEvent(eventPtr, device);
        InputSystem.onAfterUpdate += AfterUpdate;
        Debug.Log(Tag + "on");
    }

    static PadTracker Track(Gamepad pad)
    {
        ButtonControl[] controls =
        {
            pad.buttonSouth, pad.buttonEast, pad.buttonWest, pad.buttonNorth,
            pad.leftShoulder, pad.rightShoulder, pad.leftStickButton, pad.rightStickButton,
            pad.startButton, pad.selectButton,
        };

        bool isAgc = pad.stateBlock.format == AgcFormat;
        var slots = new List<ButtonSlot>(controls.Length);
        for (int i = 0; i < controls.Length; i++)
        {
            ButtonControl c = controls[i];
            if (c == null) continue;
            bool pressed = c.isPressed;
            var slot = new ButtonSlot
            {
                Control = c,
                Offset = AndroidButtonOffsets[i],
            };
            slot.Legacy.Init(pressed);
            slot.Event.Init(pressed);
            slots.Add(slot);
        }

        if (!isAgc)
        {
            Debug.Log(Tag + "tracking " + slots.Count + " buttons on '"
                      + pad.displayName + "' (" + pad.layout + ", source=events)");
        }
        else
        {
            s_SlotsDirty = true;
        }

        return new PadTracker
        {
            Pad = pad,
            IsAgc = isAgc,
            BaseKey = KeyCode.None,
            Buttons = slots.ToArray(),
        };
    }

    static void RefreshSlotsIfNeeded(ReadOnlyArray<Gamepad> pads)
    {
        int agcCount = 0;
        for (int i = 0; i < pads.Count; i++)
        {
            Gamepad pad = pads[i];
            if (!s_Pads.TryGetValue(pad.deviceId, out PadTracker tracker) || tracker.Pad != pad)
            {
                s_Pads[pad.deviceId] = tracker = Track(pad);
            }
            if (tracker.IsAgc) agcCount++;
        }

        if (agcCount != s_LastAgcCount)
        {
            s_LastAgcCount = agcCount;
            s_SlotsDirty = true;
        }

        if (!s_SlotsDirty) return;
        s_SlotsDirty = false;

        if (agcCount == 0) return;

        s_NameScratch.Clear();
        for (int i = 0; i < pads.Count; i++)
        {
            PadTracker tracker = s_Pads[pads[i].deviceId];
            if (tracker.IsAgc)
                s_NameScratch.Add(tracker.Pad.displayName ?? string.Empty);
        }

        if (s_KeyScratch.Length < agcCount)
            s_KeyScratch = new KeyCode[agcCount];

        string[] joyNames = null;
        if (agcCount > 1)
        {
            try { joyNames = Input.GetJoystickNames(); }
            catch (Exception) { joyNames = null; }
        }

        ResolveLegacyBaseKeys(s_NameScratch, joyNames, s_KeyScratch);

        int agcIndex = 0;
        for (int i = 0; i < pads.Count; i++)
        {
            PadTracker tracker = s_Pads[pads[i].deviceId];
            if (!tracker.IsAgc) continue;

            KeyCode assigned = s_KeyScratch[agcIndex++];
            if (assigned == tracker.BaseKey) continue;

            KeyCode previous = tracker.BaseKey;
            tracker.BaseKey = assigned;
            for (int b = 0; b < tracker.Buttons.Length; b++)
            {
                ButtonSlot slot = tracker.Buttons[b];
                // Start clean when an idle second pad wakes up and claims its
                // slot so the press that woke it is detected immediately.
                bool initHeld = previous != KeyCode.None && assigned != KeyCode.None
                    && Input.GetKey(assigned + slot.Offset);
                slot.Legacy.Init(initHeld);
                slot.Event.Init(slot.Control.isPressed);
            }

            Debug.Log(Tag + "tracking " + tracker.Buttons.Length + " buttons on '"
                      + tracker.Pad.displayName + "' (" + tracker.Pad.layout
                      + ", source=" + (assigned != KeyCode.None ? "legacy " + assigned : "events-pending-slot") + ")");
        }
    }

    static void BeforeUpdate()
    {
        if (InputState.currentUpdateType != InputUpdateType.Dynamic) return;
        if (Time.frameCount == s_Frame) return;
        s_Frame = Time.frameCount;
        try
        {
            var pads = Gamepad.all;
            RefreshSlotsIfNeeded(pads);

            for (int i = 0; i < pads.Count; i++)
            {
                Gamepad pad = pads[i];
                if (!s_Pads.TryGetValue(pad.deviceId, out PadTracker tracker)) continue;
                if (tracker.IsAgc && tracker.BaseKey != KeyCode.None) continue;

                // Event-latch fallback: undo any forced state from the previous
                // frame before new events are applied.
                bool anyRestore = false;
                for (int b = 0; b < tracker.Buttons.Length; b++)
                {
                    if (tracker.Buttons[b].Event.Forced) { anyRestore = true; break; }
                }

                if (!anyRestore)
                {
                    for (int b = 0; b < tracker.Buttons.Length; b++)
                        tracker.Buttons[b].Event.BeginFrame(out _);
                    continue;
                }

                using (StateEvent.From(pad, out InputEventPtr eventPtr))
                {
                    for (int b = 0; b < tracker.Buttons.Length; b++)
                    {
                        ButtonSlot slot = tracker.Buttons[b];
                        if (slot.Event.BeginFrame(out bool restore))
                            slot.Control.WriteValueIntoEvent(restore ? 1f : 0f, eventPtr);
                    }
                    InputState.Change(pad, eventPtr);
                }
            }
        }
        catch (Exception e)
        {
            Debug.LogWarning(Tag + e);
        }
    }

    static void OnEvent(InputEventPtr eventPtr, InputDevice device)
    {
        if (!(device is Gamepad)) return;
        if (!eventPtr.IsA<StateEvent>() && !eventPtr.IsA<DeltaStateEvent>()) return;
        if (!s_Pads.TryGetValue(device.deviceId, out PadTracker tracker))
        {
            s_SlotsDirty = true;
            return;
        }

        if (tracker.IsAgc)
        {
            if (tracker.BaseKey != KeyCode.None)
                return;
            // When a second 'AGC' pad sends its first event, libunity.so has
            // just registered its slot in Input.GetJoystickNames(). Keep
            // feeding the fallback latch too until the slot resolves.
            s_SlotsDirty = true;
        }

        for (int b = 0; b < tracker.Buttons.Length; b++)
        {
            ButtonSlot slot = tracker.Buttons[b];
            if (!slot.Control.ReadValueFromEvent(eventPtr, out float value)) continue;
            slot.Event.OnEvent(slot.Control.IsValueConsideredPressed(value));
        }
    }

    static void AfterUpdate()
    {
        if (InputState.currentUpdateType != InputUpdateType.Dynamic) return;
        try
        {
            var pads = Gamepad.all;
            if (s_SlotsDirty) RefreshSlotsIfNeeded(pads);

            int frame = Time.frameCount;
            if (frame != s_AfterFrame)
            {
                s_AfterFrame = frame;
                float now = Time.unscaledTime;
                s_FlushFrame = (now - s_LastUnscaledTime) > FlushGapSeconds;
                s_LastUnscaledTime = now;
            }
            bool flush = s_FlushFrame;

            for (int i = 0; i < pads.Count; i++)
            {
                Gamepad pad = pads[i];
                if (!s_Pads.TryGetValue(pad.deviceId, out PadTracker tracker)) continue;

                if (tracker.IsAgc && tracker.BaseKey != KeyCode.None)
                    ApplyLegacyPad(pad, tracker, frame, flush);
                else
                    ApplyEventPad(pad, tracker, frame);
            }
        }
        catch (Exception e)
        {
            Debug.LogWarning(Tag + e);
        }
    }

    static void ApplyLegacyPad(Gamepad pad, PadTracker tracker, int frame, bool flush)
    {
        ButtonSlot[] buttons = tracker.Buttons;
        KeyCode baseKey = tracker.BaseKey;

        // Fast path: sample all buttons first and only allocate a StateEvent
        // when at least one button disagrees with AndroidGamepad's state.
        int dirtyMask = 0;
        for (int b = 0; b < buttons.Length; b++)
        {
            ButtonSlot slot = buttons[b];
            KeyCode key = baseKey + slot.Offset;
            bool desired = slot.Legacy.Sample(
                frame,
                Input.GetKey(key),
                Input.GetKeyDown(key),
                Input.GetKeyUp(key),
                flush,
                out RescueKind rescued);

            if (rescued != RescueKind.None)
                LogRescue(slot.Control.name, rescued, frame);

            if (desired != slot.Control.isPressed)
                dirtyMask |= 1 << b;
        }

        if (dirtyMask == 0) return;

        using (StateEvent.From(pad, out InputEventPtr eventPtr))
        {
            for (int b = 0; b < buttons.Length; b++)
            {
                if ((dirtyMask & (1 << b)) == 0) continue;
                ButtonSlot slot = buttons[b];
                slot.Control.WriteValueIntoEvent(slot.Legacy.LastShown ? 1f : 0f, eventPtr);
            }
            InputState.Change(pad, eventPtr);
        }
    }

    static void ApplyEventPad(Gamepad pad, PadTracker tracker, int frame)
    {
        ButtonSlot[] buttons = tracker.Buttons;
        int forcedMask = 0;
        for (int b = 0; b < buttons.Length; b++)
        {
            ButtonSlot slot = buttons[b];
            if (!slot.Event.EndUpdate(out _, out RescueKind rescued)) continue;
            forcedMask |= 1 << b;
            if (rescued != RescueKind.None)
                LogRescue(slot.Control.name, rescued, frame);
        }

        if (forcedMask == 0) return;

        using (StateEvent.From(pad, out InputEventPtr eventPtr))
        {
            for (int b = 0; b < buttons.Length; b++)
            {
                if ((forcedMask & (1 << b)) == 0) continue;
                ButtonSlot slot = buttons[b];
                slot.Control.WriteValueIntoEvent(!slot.Event.AtStart ? 1f : 0f, eventPtr);
            }
            InputState.Change(pad, eventPtr);
        }
    }

    static void LogRescue(string controlName, RescueKind kind, int frame)
    {
        Debug.Log(Tag + (kind == RescueKind.Repress ? "re-press" : "tap")
                  + " on " + controlName + " kept for one frame  frame=" + frame);
    }
#endif
}
#endif
