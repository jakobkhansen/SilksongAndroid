// DsCycleLayout — where a cycling tool's state icons sit, in the game's units.
//
// No UI in here, so the tests can run it. DsCycleRow draws the art.
//
// The game's ToolCycleIconDescription hides the states the player has not got
// and lets a HorizontalCentredLayout close the row up around the rest, so the
// Linecaster with two lures shows two icons centred where three would be, not
// three with a hole in them.

#if UNITY_ANDROID && !UNITY_EDITOR
public static class DsCycleLayout
{
    /// <summary>
    /// Each state's x offset from the row's centre, or NaN for a state that is
    /// not shown. <paramref name="spacing"/> is centre-to-centre.
    /// </summary>
    public static float[] Offsets(bool[] available, float spacing)
    {
        int n = available != null ? available.Length : 0;
        var x = new float[n];
        int shown = Shown(available);
        int rank = 0;
        for (int i = 0; i < n; i++)
        {
            if (!available[i]) { x[i] = float.NaN; continue; }
            x[i] = (rank - (shown - 1) * 0.5f) * spacing;
            rank++;
        }
        return x;
    }

    /// <summary>The game draws no row at all unless there is a choice to make.</summary>
    public static bool Visible(bool[] available)
    {
        return Shown(available) > 1;
    }

    static int Shown(bool[] available)
    {
        int shown = 0;
        if (available != null)
            for (int i = 0; i < available.Length; i++) if (available[i]) shown++;
        return shown;
    }
}
#endif
