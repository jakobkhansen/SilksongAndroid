// DsCycleRow — the Linecaster's lures under its description, as the game draws
// them: every lure you have, the current one full size inside a selector, the
// others a little smaller, and the selector gliding across when CHANGE LURE is
// pressed.
//
// Nothing here is our art. The row is the tool's own ExtraDescriptionSection,
// a prefab holding a ToolCycleIconDescription ("Linecaster Extra Description"
// in toolitems.bundle):
//
//     Active Parent
//       Selector       SpriteRenderer, scale 1.4
//       Lures          scale 1.2, HorizontalCentredLayout
//         Lure Basic   SpriteRenderer at x -1.5
//         Lure Lava    SpriteRenderer at x  0
//         Lure Locket  SpriteRenderer at x  1.5
//
// with the selected icon at selectedIconScale (1.0), the rest at
// deselectedIconScale (0.9), and the selector moving over selectorMoveDuration
// (0.1 s) along selectorMoveCurve. Those are read off the prefab at runtime
// rather than copied, and by name rather than by type, because the component
// and ToolItemCycleState only exist from the Sea of Sorrow update on and the
// patches also have to compile against the game before it.

#if UNITY_ANDROID && !UNITY_EDITOR
using System;
using System.Collections.Generic;
using System.Reflection;
using UnityEngine;
using UnityEngine.UI;

public class DsCycleRow
{
    // The game's own scale for this art. Its inventory is 1080 px tall and
    // draws these at about 62 px per unit; so is this panel, so the lures come
    // out the size they are on the top screen unless the column is too narrow.
    const float GameUnitPx = 62f;
    const float GapAbove = 30f;
    const BindingFlags Priv = BindingFlags.NonPublic | BindingFlags.Instance;
    const BindingFlags Pub = BindingFlags.Public | BindingFlags.Instance;

    class Art
    {
        public Sprite Selector;
        public float SelectorScale;
        public Sprite[] Icons;
        public float IconScale;
        public float Spacing;
        public float Selected = 1f, Deselected = 0.9f, MoveTime = 0.1f;
        public AnimationCurve Curve;
        public MethodInfo IsAvailable;
        public PropertyInfo Current;
    }

    RectTransform _root;
    Image _selector;
    readonly List<Image> _icons = new List<Image>();
    readonly Dictionary<string, Art> _artByTool = new Dictionary<string, Art>();

    ToolItem _tool;
    Art _art;
    bool[] _available;
    float[] _x;
    float _k, _rowH, _maxWidth;
    int _index = -1;
    float _nextAvailabilityCheck;

    float _t = 1f;
    float _selFrom, _selTo;
    float[] _scaleFrom, _scaleTo;

    public void Build(RectTransform host)
    {
        _root = DsWidgets.Rect(host, "cycle-row");
        _root.anchorMin = _root.anchorMax = new Vector2(0f, 1f);
        _root.pivot = new Vector2(0.5f, 0.5f);
        _root.sizeDelta = Vector2.zero;
        _selector = DsWidgets.Icon(_root, "selector", null, Color.white);
        DsWidgets.SetActive(_root, false);
    }

    public void Hide()
    {
        _tool = null;
        _art = null;
        DsWidgets.SetActive(_root, false);
    }

    /// <param name="tool">The tool whose description is showing, or null.</param>
    /// <param name="textBottom">Where that description's prose ends, host space.</param>
    public void Tick(float dt, ToolItem tool, float centreX, float textBottom, float maxWidth)
    {
        if (_root == null) return;

        if (tool != _tool || maxWidth != _maxWidth)
        {
            _tool = tool;
            _maxWidth = maxWidth;
            _art = tool != null ? ArtFor(tool) : null;
            _available = null;
            _index = -1;
        }
        if (_art == null) { DsWidgets.SetActive(_root, false); return; }

        // Lures are picked up mid-game; a new one has to appear in the row
        // without the player having to look away and back.
        if (_available == null || Time.unscaledTime >= _nextAvailabilityCheck)
        {
            _nextAvailabilityCheck = Time.unscaledTime + 1f;
            var now = Availability();
            if (_available == null || !Same(now, _available))
            {
                _available = now;
                Layout();
                _index = -1;
            }
        }
        if (!DsCycleLayout.Visible(_available)) { DsWidgets.SetActive(_root, false); return; }
        DsWidgets.SetActive(_root, true);

        int index = CurrentIndex();
        if (index != _index) MoveTo(index, instant: _index < 0);

        _root.anchoredPosition = new Vector2(centreX, -(textBottom + GapAbove + _rowH * 0.5f));
        Step(dt);
    }

    // ── the game's data ─────────────────────────────────────────────────────

    Art ArtFor(ToolItem tool)
    {
        Art art;
        if (_artByTool.TryGetValue(tool.name, out art)) return art;
        art = null;
        try { art = ReadArt(tool); }
        catch (Exception e) { Debug.LogWarning("[DualScreen] cycle row for " + tool.name + ": " + e.Message); }
        _artByTool[tool.name] = art;
        return art;
    }

    static Art ReadArt(ToolItem tool)
    {
        GameObject extra = tool.ExtraDescriptionSection;
        if (extra == null) return null;

        MonoBehaviour desc = null;
        foreach (var mb in extra.GetComponentsInChildren<MonoBehaviour>(true))
            if (mb != null && mb.GetType().Name == "ToolCycleIconDescription") { desc = mb; break; }
        if (desc == null) return null;

        var type = desc.GetType();
        var selector = Field<Transform>(desc, type, "selector");
        var icons = Field<Transform[]>(desc, type, "stateIcons");
        if (selector == null || icons == null || icons.Length == 0) return null;

        var toolType = tool.GetType();
        var art = new Art
        {
            IsAvailable = toolType.GetMethod("GetIsStateAvailable", Pub, null, new[] { typeof(int) }, null),
            Current = toolType.GetProperty("CurrentStateIndex", Pub),
            Selector = SpriteOf(selector),
            SelectorScale = selector.lossyScale.x,
            Icons = new Sprite[icons.Length],
            Curve = Field<AnimationCurve>(desc, type, "selectorMoveCurve"),
        };
        if (art.IsAvailable == null || art.Current == null) return null;

        float f;
        if (TryField(desc, type, "selectedIconScale", out f)) art.Selected = f;
        if (TryField(desc, type, "deselectedIconScale", out f)) art.Deselected = f;
        if (TryField(desc, type, "selectorMoveDuration", out f)) art.MoveTime = f;

        // The icons' own scale is overwritten by the selection, so the size
        // they are drawn at is their parent's.
        Transform parent = icons[0] != null ? icons[0].parent : null;
        art.IconScale = parent != null ? parent.lossyScale.x : 1f;

        for (int i = 0; i < icons.Length; i++)
            art.Icons[i] = icons[i] != null ? SpriteOf(icons[i]) : null;

        // Centre to centre, as the prefab lays them out before the layout
        // closes the row up around missing states.
        if (icons.Length > 1 && icons[0] != null && icons[icons.Length - 1] != null)
            art.Spacing = (icons[icons.Length - 1].localPosition.x - icons[0].localPosition.x)
                          / (icons.Length - 1) * art.IconScale;

        Debug.Log("[DualScreen] cycle row for " + tool.name + ": " + icons.Length + " states, spacing " +
                  art.Spacing + "u, icon scale " + art.IconScale + ", selector " +
                  (art.Selector != null ? art.Selector.name : "none") + " x" + art.SelectorScale);
        return art;
    }

    static Sprite SpriteOf(Transform t)
    {
        var sr = t.GetComponent<SpriteRenderer>();
        if (sr == null) sr = t.GetComponentInChildren<SpriteRenderer>(true);
        return sr != null ? sr.sprite : null;
    }

    static T Field<T>(object owner, Type type, string name) where T : class
    {
        var f = type.GetField(name, Priv);
        return f != null ? f.GetValue(owner) as T : null;
    }

    static bool TryField(object owner, Type type, string name, out float value)
    {
        value = 0f;
        var f = type.GetField(name, Priv);
        if (f == null || f.FieldType != typeof(float)) return false;
        value = (float)f.GetValue(owner);
        return true;
    }

    bool[] Availability()
    {
        var now = new bool[_art.Icons.Length];
        for (int i = 0; i < now.Length; i++)
        {
            try { now[i] = (bool)_art.IsAvailable.Invoke(_tool, new object[] { i }); }
            catch { now[i] = false; }
        }
        return now;
    }

    int CurrentIndex()
    {
        int i = 0;
        try { i = (int)_art.Current.GetValue(_tool, null); } catch { }
        // As UpdateSelector clamps it.
        return Mathf.Clamp(i, 0, _art.Icons.Length - 1);
    }

    static bool Same(bool[] a, bool[] b)
    {
        if (a.Length != b.Length) return false;
        for (int i = 0; i < a.Length; i++) if (a[i] != b[i]) return false;
        return true;
    }

    // ── drawing ─────────────────────────────────────────────────────────────

    void Layout()
    {
        int n = _art.Icons.Length;
        while (_icons.Count < n)
            _icons.Add(DsWidgets.Icon(_root, "state" + _icons.Count, null, Color.white));
        for (int i = n; i < _icons.Count; i++) DsWidgets.SetActive(_icons[i].rectTransform, false);

        _x = DsCycleLayout.Offsets(_available, _art.Spacing);

        // In game units: the row from the first icon's centre to the last,
        // plus whichever is wider of an icon and the selector around it.
        float iconW = 0f, iconH = 0f;
        for (int i = 0; i < n; i++)
        {
            var s = _art.Icons[i];
            if (s == null || !_available[i]) continue;
            iconW = Mathf.Max(iconW, s.bounds.size.x * _art.IconScale * _art.Selected);
            iconH = Mathf.Max(iconH, s.bounds.size.y * _art.IconScale * _art.Selected);
        }
        float selW = _art.Selector != null ? _art.Selector.bounds.size.x * _art.SelectorScale : 0f;
        float selH = _art.Selector != null ? _art.Selector.bounds.size.y * _art.SelectorScale : 0f;
        float span = 0f;
        for (int i = 0; i < n; i++)
            if (_available[i]) span = Mathf.Max(span, Mathf.Abs(_x[i]) * 2f);
        span += Mathf.Max(iconW, selW);

        _k = span > 0f ? Mathf.Min(GameUnitPx, _maxWidth / span) : GameUnitPx;
        _rowH = Mathf.Max(iconH, selH) * _k;

        for (int i = 0; i < n; i++)
        {
            var img = _icons[i];
            bool on = _available[i] && _art.Icons[i] != null;
            DsWidgets.SetActive(img.rectTransform, on);
            if (on) Draw(img, _art.Icons[i], _x[i] * _k, _art.IconScale * _k);
        }
        DsWidgets.SetActive(_selector.rectTransform, _art.Selector != null);
        if (_art.Selector != null) Draw(_selector, _art.Selector, 0f, _art.SelectorScale * _k);

        _scaleFrom = new float[n];
        _scaleTo = new float[n];
    }

    /// <summary>
    /// Draw a sprite where a SpriteRenderer at local x <paramref name="x"/>
    /// would, at <paramref name="pxPerUnit"/>.
    ///
    /// A sprite-mesh Image maps each vertex through `v / bounds.size * rectSize`
    /// and then shifts it by `(rectPivot - spritePivot) * rectSize`. Sizing the
    /// rect to the bounds and pivoting it on the sprite's own pivot cancels
    /// both, leaving `v * pxPerUnit` about the pivot -- the renderer's maths --
    /// so trimmed atlas art lands where the game puts it and scales about the
    /// same point.
    /// </summary>
    static void Draw(Image img, Sprite sprite, float x, float pxPerUnit)
    {
        img.sprite = sprite;
        img.color = Color.white;
        img.useSpriteMesh = true;
        img.preserveAspect = false;

        var rt = img.rectTransform;
        Vector2 full = sprite.rect.size;
        rt.anchorMin = rt.anchorMax = new Vector2(0.5f, 0.5f);
        rt.pivot = new Vector2(full.x > 0f ? sprite.pivot.x / full.x : 0.5f,
                               full.y > 0f ? sprite.pivot.y / full.y : 0.5f);
        Vector3 b = sprite.bounds.size;
        rt.sizeDelta = new Vector2(b.x * pxPerUnit, b.y * pxPerUnit);
        rt.anchoredPosition = new Vector2(x, 0f);
    }

    void MoveTo(int index, bool instant)
    {
        if (index < 0 || index >= _x.Length || float.IsNaN(_x[index]))
        {
            index = Array.FindIndex(_available, a => a);
            if (index < 0) return;
        }

        float selNow = _selector.rectTransform.anchoredPosition.x;
        _selFrom = instant ? _x[index] * _k : selNow;
        _selTo = _x[index] * _k;
        for (int i = 0; i < _scaleTo.Length; i++)
        {
            float now = _icons[i].rectTransform.localScale.x;
            _scaleTo[i] = i == index ? _art.Selected : _art.Deselected;
            _scaleFrom[i] = instant ? _scaleTo[i] : now;
        }
        _index = index;
        _t = instant || _art.MoveTime <= 0f ? 1f : 0f;
        Apply();
    }

    void Step(float dt)
    {
        if (_t >= 1f) return;
        _t = Mathf.Min(1f, _t + dt / _art.MoveTime);
        Apply();
    }

    void Apply()
    {
        float e = _art.Curve != null ? _art.Curve.Evaluate(_t) : _t;
        var p = _selector.rectTransform.anchoredPosition;
        _selector.rectTransform.anchoredPosition = new Vector2(Mathf.LerpUnclamped(_selFrom, _selTo, e), p.y);
        for (int i = 0; i < _scaleTo.Length; i++)
        {
            float s = Mathf.Lerp(_scaleFrom[i], _scaleTo[i], _t);
            _icons[i].rectTransform.localScale = new Vector3(s, s, 1f);
        }
    }
}
#endif
