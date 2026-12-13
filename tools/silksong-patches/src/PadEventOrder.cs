// PadEventOrder -- an Android pad's events are applied in the order they
// arrive (#17).
//
// The Input System drops a state event that is older than the last one it
// applied to the device. Unity's engine stamps each Android pad event by
// converting Android's event time to its own clock, and that conversion
// jitters by a few microseconds. When one report from the pad carries two key
// changes -- two buttons pressed together, one let go while another is
// pressed, two let go together -- Android delivers two key events with the
// same time, and the second often comes out a hair "older" than the first
// and is thrown away. A dropped press is lost; a dropped release leaves the
// button held until the pad next reports anything -- with the sticks at
// rest, until the next button change -- and swallows the next press of it.
// On an AYN Thor the second of two simultaneous presses was lost in 25 of 50
// tries, even held for 40 ms.
//
// For these pads that rule is wrong anyway. The engine keeps one state per
// pad and sends all of it with every event ('AGC ' state events), in the order
// it receives them from Android, so the event that arrives last is always
// the newest state, whatever its timestamp says. So an Android pad's state
// event that is about to be dropped as stale is applied here instead, with
// InputState.Change, and marked handled so the Input System skips it.
// (Re-stamping the event would not do: the Input System reads its time
// before calling listeners.) TriggerClick's rewrite is applied first, since
// listeners run in no particular order.
//
// The first few are logged as "[PadEventOrder] ...".

#if UNITY_ANDROID && !UNITY_EDITOR
using System;
using UnityEngine;
using UnityEngine.InputSystem;
using UnityEngine.InputSystem.LowLevel;
using UnityEngine.InputSystem.Utilities;

public static class PadEventOrder
{
    const string Tag = "[PadEventOrder] ";
    const int LOG_FIRST = 5;

    static readonly FourCC s_Format = new FourCC('A', 'G', 'C', ' ');
    static int s_Logged;

    [RuntimeInitializeOnLoadMethod(RuntimeInitializeLoadType.BeforeSceneLoad)]
    static void Bootstrap()
    {
        InputSystem.onEvent += (eventPtr, device) => OnEvent(eventPtr, device);
        Debug.Log(Tag + "on");
    }

    static unsafe void OnEvent(InputEventPtr eventPtr, InputDevice device)
    {
        if (device.stateBlock.format != s_Format || eventPtr.handled) return;
        if (!eventPtr.IsA<StateEvent>() || StateEvent.From(eventPtr)->stateFormat != s_Format) return;
        double last = device.lastUpdateTime;
        double time = eventPtr.time;
        if (time >= last) return;
        try
        {
            TriggerClick.Rewrite(eventPtr, device);
            InputState.Change(device, eventPtr);
            eventPtr.handled = true;
        }
        catch (Exception e)
        {
            Debug.LogWarning(Tag + e);
            return;
        }
        if (s_Logged < LOG_FIRST)
        {
            s_Logged++;
            Debug.Log(Tag + "event " + ((last - time) * 1000).ToString("F3") + " ms behind on '"
                      + device.displayName + "' applied in arrival order  frame=" + Time.frameCount);
        }
    }
}
#endif