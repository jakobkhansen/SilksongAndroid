using System;
using System.Linq;
using UnityEngine;

static class Program
{
    static int assertions;

    static void Main()
    {
        Mapping();
        Layout();
        CanvasEdges();
        ShellGestures();
        HudVisibility();
        HudScopes();
        HudFraming();
        FastTap();
        Cancellation();
        Resize();
        Pinch();
        DragAndFling();
        ZoomSlider();
        GamepadLegacyLatch();
        GamepadEventLatch();
        GamepadSlotResolution();
        Console.WriteLine("Dual-screen layout, HUD routing, gestures and gamepad latch: " + assertions + " assertions passed");
    }

    static void Assert(bool condition, string message)
    {
        assertions++;
        if (!condition) throw new Exception(message);
    }

    static DsTouch.Point P(TouchPhase phase, float x, float y, double time, int id = 0) =>
        new DsTouch.Point { Phase = phase, Position = new Vector2(x, y), Time = time, FingerId = id };

    static void Types(DsInput input, params DsGestureType[] expected)
    {
        Assert(input.Gestures.Select(g => g.Type).SequenceEqual(expected),
            "Unexpected gestures: " + string.Join(", ", input.Gestures.Select(g => g.Type)));
    }

    static void Mapping()
    {
        // Insets, density, a resized surface and a different canvas scale.
        var surfaces = new[] {
            new Vector2(1240, 1080), new Vector2(1240, 969),
            new Vector2(992, 864), new Vector2(2480, 2160),
        };
        var canvases = new[] {
            new Vector2(1240, 1080), new Vector2(1309, 1023),
        };
        foreach (var surface in surfaces)
        foreach (var canvas in canvases)
        foreach (float inset in new[] { 0f, 55f, 111f })
        foreach (float y in new[] { 1f, 80f, 159f, 300f, 800f, 952f, 1000f, 1079f })
        for (int tab = 0; tab < 5; tab++)
        {
            float x = (tab + 0.5f) * 1240f / 5f;
            Vector2 rendered = new Vector2(x / canvas.x * surface.x,
                                           y / canvas.y * surface.y + inset);
            Vector2 local = rendered - new Vector2(0, inset);
            Vector2 mapped = DsTouch.MapToCanvas(
                new Vector2(local.x / surface.x, local.y / surface.y), canvas, 1080);
            Assert(Math.Abs(mapped.x - x) < 0.001f && Math.Abs(1080 - mapped.y - y) < 0.001f,
                "A rendered point did not map back into its own layout");
            var layout = new DsLayout(1240, 1080);
            int hit = layout.TabAt(layout.ToLayout(mapped), 5);
            // A float round trip at the exact divider can land on either side.
            bool atDivider = Math.Abs(y - layout.Tabs.y) < 0.001f;
            Assert(atDivider ? hit == tab || hit == -1 : hit == (y >= layout.Tabs.y ? tab : -1),
                "Wrong bottom tab: surface=" + surface + " canvas=" + canvas + " inset=" + inset +
                " y=" + y + " mapped-y=" + layout.ToLayout(mapped).y.ToString("R") + " hit=" + hit);
        }
    }

    static void Layout()
    {
        var thor = new DsLayout(1240, 1080);
        Assert(thor.Hud.height == 240f && thor.Tabs.height == 140f && thor.Body.height == 700f,
            "The Thor layout does not reserve the requested HUD and tab space");
        foreach (float width in new[] { 992f, 1240f, 1920f })
        foreach (float height in new[] { 720f, 969f, 1080f, 1440f })
        {
            var layout = new DsLayout(width, height);
            Assert(layout.Hud.y == 0f && Math.Abs(layout.Hud.yMax - layout.Body.y) < 0.001f, "HUD/body boundary differs");
            Assert(Math.Abs(layout.Body.yMax - layout.Tabs.y) < 0.001f &&
                   Math.Abs(layout.Tabs.yMax - height) < 0.001f, "Body/tab boundary differs");
            Assert(layout.Body.height > 0 && layout.Hud.width == width, "Invalid content bounds");
            Assert(layout.TabAt(new Vector2(width * 0.5f, 40), 5) == -1, "Old top tabs are still live");
            for (int count = 1; count <= 5; count++)
            for (int i = 0; i < count; i++)
            {
                Rect tab = layout.TabRect(i, count);
                Assert(layout.TabAt(tab.center, count) == i, "Tab centers disagree with hit testing");
                Assert(Math.Abs(tab.yMax - height) < 0.001f, "Tab does not touch the bottom edge");
            }
            Assert(layout.TabAt(new Vector2(-1, height - 1), 5) == -1, "Left overflow selected a tab");
            Assert(layout.TabAt(new Vector2(width, height - 1), 5) == -1, "Right overflow selected a tab");
            Assert(layout.TabAt(new Vector2(1, height), 5) == -1, "Bottom overflow selected a tab");
            Assert(layout.TabAt(layout.Tabs.center, 0) == -1, "Empty tab bar selected a tab");
            Assert(layout.TabAt(new Vector2(1, layout.Tabs.y), 5) == 0, "Exact top edge missed the tab");
            Assert(layout.TabAt(new Vector2(1, layout.Tabs.y - 0.125f), 5) == -1, "Body edge selected a tab");

            foreach (var local in new[] {
                new Rect(20, 72, width - 40, layout.Body.height - 92),
                new Rect(width - 270, 8, 250, 52),
                new Rect(20, 20, 400, layout.Body.height - 40),
            })
            {
                Rect panel = layout.InBody(local);
                Assert(panel.y == local.y + layout.Body.y && panel.x == local.x, "Body offset was not applied");
                Assert(panel.yMin >= layout.Body.yMin && panel.yMax <= layout.Body.yMax,
                    "Content hitbox overlaps the HUD or bottom tabs");
            }
        }
        Throws<ArgumentOutOfRangeException>(() => new DsLayout(0, 1080));
        Throws<ArgumentOutOfRangeException>(() => new DsLayout(1240, float.NaN));
        Throws<ArgumentOutOfRangeException>(() => DsLayout.Current.TabRect(5, 5));
    }

    static DsGesture Gesture(DsGestureType type, Vector2 point, DsLayout layout) =>
        new DsGesture { Type = type, Position = new Vector2(point.x, layout.InputHeight - point.y), Scale = 1f };

    static void CanvasEdges()
    {
        DsPresentation.LayoutSize = Vector2.zero;
        Assert(DsLayout.Current.Width == 1240 && DsLayout.Current.Height == 1080,
            "A not-yet-laid-out canvas blocked shell startup");
        DsPresentation.LayoutSize = new Vector2(1240, 1080);
        foreach (Vector2 canvas in new[] {
            new Vector2(1240, 1080), new Vector2(1309, 1023), new Vector2(1160, 1155),
        })
        foreach (Vector2 surface in new[] { new Vector2(1240, 1080), new Vector2(1240, 969) })
        foreach (float inputHeight in new[] { 969f, 1080f })
        {
            var layout = new DsLayout(canvas.x, canvas.y, inputHeight);
            Assert(Math.Abs(layout.Tabs.yMax / canvas.y * surface.y - surface.y) < 0.001f,
                "Tab strip does not end at the physical surface edge");
            Assert(layout.MatchesSize(canvas), "Current canvas requested another rebuild");
            Assert(!layout.MatchesSize(canvas + new Vector2(0, 1)), "Canvas resize was not detected");
            for (int i = 0; i < 5; i++)
            {
                var tab = layout.TabRect(i, 5);
                Vector2 pixels = new Vector2(tab.center.x / canvas.x * surface.x, tab.center.y / canvas.y * surface.y);
                Vector2 mapped = DsTouch.MapToCanvas(
                    new Vector2(pixels.x / surface.x, pixels.y / surface.y), canvas, inputHeight);
                Assert(layout.TabAt(layout.ToLayout(mapped), 5) == i,
                    "Bottom tab did not hit after canvas scaling");
                Vector2 bottom = DsTouch.MapToCanvas(new Vector2((i + 0.5f) / 5f, 0.999f), canvas, inputHeight);
                Assert(layout.TabAt(layout.ToLayout(bottom), 5) == i, "Physical bottom edge missed the tab strip");
            }
        }
    }

    static void ShellGestures()
    {
        var layout = new DsLayout(1240, 1080);
        var routing = new DsShellInput();
        int tab;
        for (int i = 0; i < 5; i++)
        {
            Vector2 point = layout.TabRect(i, 5).center;
            Assert(routing.Route(Gesture(DsGestureType.Down, point, layout), layout, 5, out tab) == DsGestureTarget.None,
                "Tab press reached the content");
            routing.Route(Gesture(DsGestureType.Up, point, layout), layout, 5, out tab);
            Assert(routing.Route(Gesture(DsGestureType.Tap, point, layout), layout, 5, out tab) == DsGestureTarget.Tab &&
                   tab == i, "Bottom tap did not select its tab");
        }
        foreach (Vector2 start in new[] { layout.Hud.center, layout.Tabs.center })
        {
            routing.Route(Gesture(DsGestureType.Down, start, layout), layout, 5, out tab);
            foreach (var type in new[] { DsGestureType.Drag, DsGestureType.Pinch, DsGestureType.Tap })
                Assert(routing.Route(Gesture(type, layout.Body.center, layout), layout, 5, out tab) == DsGestureTarget.None,
                    "A gesture from the frame leaked into the body");
        }
        routing.Route(Gesture(DsGestureType.Down, layout.Body.center, layout), layout, 5, out tab);
        Assert(routing.Route(Gesture(DsGestureType.Drag, layout.Body.center, layout), layout, 5, out tab) == DsGestureTarget.Body,
            "Body drag was lost");
        Assert(routing.Route(Gesture(DsGestureType.Drag, layout.Tabs.center, layout), layout, 5, out tab) == DsGestureTarget.None,
            "Dragging into tabs scrolled the content");
        Assert(routing.Route(Gesture(DsGestureType.Up, layout.Tabs.center, layout), layout, 5, out tab) == DsGestureTarget.Body,
            "Drag release outside the body was lost");
        Assert(routing.Route(Gesture(DsGestureType.Pinch, layout.Body.center, layout), layout, 5, out tab) == DsGestureTarget.Body,
            "Pinch after the recognizer's Up was lost");
        Assert(routing.Route(Gesture(DsGestureType.Tap, layout.Tabs.center, layout), layout, 5, out tab) == DsGestureTarget.None,
            "A body gesture switched tabs");
        routing.Reset();
        Assert(routing.Route(Gesture(DsGestureType.Tap, layout.Body.center, layout), layout, 5, out tab) == DsGestureTarget.None,
            "A tap survived suspension");
    }

    static void HudVisibility()
    {
        Assert(DsHudRouting.CanvasCanPresent(true, RenderMode.ScreenSpaceCamera, 0, true, 1, 1),
            "A live second-screen camera was rejected by the overlay-only canvas display field");
        Assert(!DsHudRouting.CanvasCanPresent(true, RenderMode.ScreenSpaceCamera, 1, true, 0, 1),
            "A primary camera was accepted because the canvas's unused display field named the second screen");
        Assert(!DsHudRouting.CanvasCanPresent(true, RenderMode.ScreenSpaceCamera, 1, false, 1, 1),
            "A disabled camera was treated as ready");
        Assert(!DsHudRouting.CanvasCanPresent(true, RenderMode.ScreenSpaceCamera, 1, false, -1, 1),
            "A missing camera was treated as ready");
        Assert(!DsHudRouting.CanvasCanPresent(false, RenderMode.ScreenSpaceCamera, 0, true, 1, 1),
            "A disabled canvas was treated as ready");
        Assert(DsHudRouting.CanvasCanPresent(true, RenderMode.ScreenSpaceOverlay, 1, false, -1, 1),
            "Overlay mode incorrectly required a render camera");
        Assert(!DsHudRouting.CanvasCanPresent(true, RenderMode.ScreenSpaceOverlay, 0, true, 1, 1),
            "A primary overlay was accepted because of its unused camera");
        Assert(!DsHudRouting.CanvasCanPresent(false, RenderMode.ScreenSpaceOverlay, 1, false, -1, 1),
            "A disabled overlay was treated as ready");
        Assert(!DsHudRouting.CanvasCanPresent(true, RenderMode.WorldSpace, 1, true, 1, 1),
            "An unsupported world-space canvas was treated as a secondary display");
        Assert(!DsHudRouting.HasPresentedFrame(true, -1, 0), "Missing capture was considered presented");
        Assert(!DsHudRouting.HasPresentedFrame(false, 99, 100), "Transparent HUD was considered presented");
        Assert(!DsHudRouting.HasPresentedFrame(true, 100, 100), "First capture hid the top HUD before canvas rebuild");
        Assert(!DsHudRouting.HasPresentedFrame(true, 98, 100), "Stale capture was considered presented");
        Assert(DsHudRouting.HasPresentedFrame(true, 99, 100), "Previous capture was not handed to the canvas");
        foreach (bool show in new[] { false, true })
        foreach (bool ready in new[] { false, true })
        foreach (bool native in new[] { false, true })
        foreach (int captured in new[] { -1, 99, 100 })
            Assert(DsHudRouting.HideOnPrimary(show, ready, native, captured, 100) ==
                   (!show && ready && native && captured == 100), "Unsafe primary HUD visibility");
        Assert(!DsHudRouting.HideOnPrimary(false, true, true, -1, -1), "An unrendered HUD suppressed the original");
        Assert(DsHudRouting.IsPrimaryCamera(0, false, 32), "Primary HUD camera not recognized");
        Assert(!DsHudRouting.IsPrimaryCamera(1, false, 32), "Secondary camera was treated as primary");
        Assert(!DsHudRouting.IsPrimaryCamera(0, true, 32), "Map render texture was treated as primary");
        Assert(DsHudRouting.IsPrimaryCamera(0, true, 32, true), "Resolution-scaled primary HUD was not recognized");
        Assert(!DsHudRouting.IsPrimaryCamera(1, true, 32, true), "A secondary target was treated as primary");
        Assert(!DsHudRouting.IsPrimaryCamera(0, false, 64), "A non-HUD camera was changed");
        int foreign = (1 << 17) | 32;
        Assert(DsHudRouting.RestoreMask(foreign, 32 | DsHudRouting.CaptureMask) ==
               (foreign | DsHudRouting.CaptureMask), "Mask restoration overwrote unrelated bits");
        Assert(DsHudRouting.RestoreMask(foreign | DsHudRouting.CaptureMask, 32) == foreign,
            "Mask restoration did not restore a cleared capture bit");
        Assert((DsHudRouting.PrimaryMask(32, true, true) & DsHudRouting.CaptureMask) == 0,
            "A hidden HUD left radial canvas batches on the primary camera");
        Assert((DsHudRouting.PrimaryMask(32, false, true) & DsHudRouting.CaptureMask) != 0,
            "First-frame/failure fallback hid the radial canvas batches");
        Assert(DsHudRouting.PrimaryMask(32, false, false) == 32,
            "A primary camera was changed without a routed canvas batch");
    }

    sealed class RenderTarget
    {
        public int Layer = DsHudRouting.SourceLayer;
        public bool Alive = true, FailCapture, FailRestore;
    }

    static DsHudRenderScope<RenderTarget> RenderScope() => new DsHudRenderScope<RenderTarget>(
        t => t != null && t.Alive, t => t.Layer, (t, layer) => {
            if (t.FailCapture && layer == DsHudRouting.CaptureLayer) throw new InvalidOperationException("capture");
            if (t.FailRestore && layer == DsHudRouting.SourceLayer)
            {
                t.FailRestore = false;
                throw new InvalidOperationException("restore");
            }
            t.Layer = layer;
        });

    static void HudScopes()
    {
        var first = new RenderTarget();
        var second = new RenderTarget();
        var world = new RenderTarget { Layer = 0 };
        var scope = RenderScope();
        scope.Begin(new[] { first, second, first, world, null });
        Assert(scope.Count == 2 && first.Layer == 3 && second.Layer == 3 && world.Layer == 0,
            "Capture changed an unowned renderer or routed a duplicate");
        Throws<InvalidOperationException>(() => scope.Begin(new[] { first }));
        scope.Restore();
        Assert(!scope.Active && first.Layer == 5 && second.Layer == 5, "Render scope did not restore the HUD");
        scope.Restore();

        scope.Begin(new[] { first, second });
        first.Layer = 7;
        second.Alive = false;
        scope.Restore();
        Assert(!scope.Active && first.Layer == 7, "Restoration overwrote a foreign change or retained destroyed objects");

        first.Layer = 5;
        var broken = new RenderTarget { FailCapture = true };
        Throws<InvalidOperationException>(() => scope.Begin(new[] { first, broken }));
        Assert(!scope.Active && first.Layer == 5 && broken.Layer == 5, "Failed capture left the HUD hidden");

        broken.FailCapture = false;
        scope.Begin(new[] { first, broken });
        broken.FailRestore = true;
        Throws<AggregateException>(() => scope.Restore());
        Assert(scope.Active && first.Layer == 5 && scope.Count == 1, "One restore failure blocked other restorations");
        scope.Restore();
        Assert(!scope.Active && broken.Layer == 5, "A failed restoration could not be retried");

        var toolSprite = new RenderTarget();
        var worldCanvas = new RenderTarget();
        var chargeRing = new RenderTarget();
        var emptyRing = new RenderTarget();
        var hudParts = new[] { toolSprite, worldCanvas, chargeRing, emptyRing };
        scope.Begin(hudParts);
        Assert(hudParts.All(p => p.Layer == DsHudRouting.CaptureLayer),
            "Tool artwork and radial canvas graphics were not routed together");
        scope.Restore();
        Assert(hudParts.All(p => p.Layer == DsHudRouting.SourceLayer),
            "Tool artwork or charge rings were left off the native layer");

        var canvasScope = RenderScope();
        canvasScope.Begin(new[] { worldCanvas, chargeRing, emptyRing });
        int batchedLayer = worldCanvas.Layer;
        scope.Begin(new[] { toolSprite });
        scope.Restore();
        Assert(canvasScope.Active && worldCanvas.Layer == batchedLayer && batchedLayer == DsHudRouting.CaptureLayer,
            "Canvas layers were restored before all cameras consumed the UI batch");
        Assert((DsHudRouting.PrimaryMask(32, true, true) & (1 << batchedLayer)) == 0,
            "Primary rendering included the captured charge-ring batch");
        Assert((DsHudRouting.PrimaryMask(32, false, true) & (1 << batchedLayer)) != 0,
            "Show-on-top did not include the captured charge-ring batch");
        canvasScope.Restore();
        Assert(new[] { worldCanvas, chargeRing, emptyRing }.All(p => p.Layer == DsHudRouting.SourceLayer),
            "Canvas batch layers were not restored before the next native update");
    }

    static void HudFraming()
    {
        var viewport = new Vector2(918, 200);
        var anchor = new Vector3(-2.13f, 0.19f, -2f);
        foreach (float pitch in new[] { 0.5f, 0.8f, 0.94f, 1.4f })
        foreach (int masks in new[] { 1, 5, 10, 20, 40 })
        {
            float rightmost = anchor.x + (masks - 1) * pitch;
            var frame = new DsHudFrame(anchor, pitch, rightmost, viewport, 1f, 1f);
            if (masks <= 10)
                Assert(Math.Abs(frame.PixelPitch - 55f) < 0.001f, "Normal mask spacing did not reach the larger target");
            else
                Assert(frame.PixelPitch < 55f, "Overflowing lifeblood was not fitted into the header");

            float halfWidth = frame.HalfHeight * viewport.x / viewport.y;
            var bounds = frame.LayoutBounds;
            Assert(frame.Position.x - halfWidth <= bounds.min.x + 0.001f &&
                   frame.Position.x + halfWidth >= bounds.max.x - 0.001f, "Health layout was cropped horizontally");
            Assert(frame.Position.y - frame.HalfHeight <= bounds.min.y + 0.001f &&
                   frame.Position.y + frame.HalfHeight >= bounds.max.y - 0.001f, "Health layout was cropped vertically");
            Assert(frame.Position.z < bounds.min.z, "HUD camera was placed behind the art");
            float pixelsPerUnit = frame.PixelPitch / pitch;
            float firstX = (anchor.x - frame.Position.x) * pixelsPerUnit + viewport.x * 0.5f;
            float firstY = viewport.y * 0.5f - (anchor.y - frame.Position.y) * pixelsPerUnit;
            Assert(Math.Abs(firstX - frame.PixelPitch * DsHudFrame.LeadPitches) < 0.001f &&
                   Math.Abs(firstY - frame.PixelPitch * DsHudFrame.AboveRowPitches) < 0.001f, "HUD moved away from its stable top-left anchor");
            Assert(new DsHudFrame(anchor, pitch, rightmost, viewport, 1f, 0.5f).HalfHeight > frame.HalfHeight,
                "Zoom-out did not widen framing");
        }
        var five = new DsHudFrame(anchor, 0.8f, anchor.x + 4 * 0.8f, viewport, 1f, 1f);
        var ten = new DsHudFrame(anchor, 0.8f, anchor.x + 9 * 0.8f, viewport, 1f, 1f);
        Assert(five.Position == ten.Position && five.HalfHeight == ten.HalfHeight,
            "Unlocking normal masks shrank or recentered the HUD");
        var repeated = new DsHudFrame(anchor, 0.8f, anchor.x + 4 * 0.8f, viewport, 1f, 1f);
        Assert(repeated.Position == five.Position && repeated.PixelPitch == five.PixelPitch,
            "Framing retained an expanded animation bound");
        var small = new DsHudFrame(anchor, 0.8f, anchor.x + 4 * 0.8f, viewport * 0.5f, 0.5f, 1f);
        Assert(Math.Abs(small.PixelPitch - 27.5f) < 0.001f, "HUD scaling did not follow the smaller canvas");

        var toolViewport = new Vector2(918, 220);
        var nativeAnchor = new Vector3(-2.13f * 0.85f, 0.19f * 0.85f, -2f);
        float nativePitch = 0.94f * 0.85f;
        float lastToolX = (3.11f + 2.4f) * 0.85f;
        foreach (int masks in new[] { 5, 10 })
        {
            float right = Math.Max(lastToolX, nativeAnchor.x + (masks - 1) * nativePitch);
            var withTools = new DsHudFrame(nativeAnchor, nativePitch, right, toolViewport, 1f, 1f);
            Assert(Math.Abs(withTools.PixelPitch - 55f) < 0.001f, "Tool icons reduced the approved health scale");
            float unitsToPixels = withTools.PixelPitch / nativePitch;
            for (int i = 0; i < 3; i++)
            {
                float x = (3.11f + i * 1.2f) * 0.85f;
                float y = -1.35f * 0.85f;
                float halfW = 1.265625f * 0.85f * 0.5f;
                float halfH = 1.328125f * 0.85f * 0.5f;
                foreach (float edgeX in new[] { x - halfW, x + halfW })
                foreach (float edgeY in new[] { y - halfH, y + halfH })
                {
                    float px = (edgeX - withTools.Position.x) * unitsToPixels + toolViewport.x * 0.5f;
                    float py = toolViewport.y * 0.5f - (edgeY - withTools.Position.y) * unitsToPixels;
                    Assert(px >= 0f && px <= toolViewport.x && py >= 0f && py <= toolViewport.y,
                        "A native tool/skill charge ring is clipped by the HUD texture");
                }
            }
        }
        Throws<ArgumentException>(() => new DsHudFrame(new Vector3(float.NaN, 0, 0), 1f, 10f, viewport, 1f, 1f));
        Throws<ArgumentOutOfRangeException>(() => new DsHudFrame(anchor, 0f, 10f, viewport, 1f, 1f));
        Throws<ArgumentOutOfRangeException>(() => new DsHudFrame(anchor, 1f, 10f, Vector2.zero, 1f, 1f));
        Throws<ArgumentOutOfRangeException>(() => new DsHudFrame(anchor, 1f, 10f, viewport, 0f, 1f));
        Throws<ArgumentOutOfRangeException>(() => new DsHudFrame(anchor, 1f, 10f, viewport, 1f, 0f));
    }

    static void Throws<T>(Action action) where T : Exception
    {
        try { action(); }
        catch (T) { assertions++; return; }
        throw new Exception("Expected " + typeof(T).Name);
    }

    static void FastTap()
    {
        var input = new DsInput();
        input.Poll(new[] { P(TouchPhase.Began, 300, 1040, 1), P(TouchPhase.Ended, 300, 1040, 1.01) }, 1);
        Types(input, DsGestureType.Down, DsGestureType.Up, DsGestureType.Tap);
        input.Poll(Array.Empty<DsTouch.Point>(), 1);
        Types(input);
        input.Poll(new[] { P(TouchPhase.Began, 400, 1040, 2), P(TouchPhase.Ended, 400, 1040, 2.1) }, 1);
        Types(input, DsGestureType.Down, DsGestureType.Up, DsGestureType.Tap);
    }

    static void Cancellation()
    {
        var input = new DsInput();
        input.Poll(new[] { P(TouchPhase.Began, 20, 30, 1), P(TouchPhase.Canceled, 20, 30, 1.1) }, 1);
        Types(input, DsGestureType.Down, DsGestureType.Up);
        input.Poll(new[] { P(TouchPhase.Moved, 25, 35, 1.2), P(TouchPhase.Ended, 25, 35, 1.3) }, 1);
        Types(input);
        input.Poll(new[] { P(TouchPhase.Began, 20, 30, 2) }, 1);
        input.Cancel();
        Types(input, DsGestureType.Up);
        input.Poll(new[] { P(TouchPhase.Ended, 20, 30, 2.1) }, 1);
        Types(input);
    }

    static void Resize()
    {
        var input = new DsInput();
        input.Poll(new[] { P(TouchPhase.Began, 20, 30, 1) }, 1);
        input.Poll(new[] { P(TouchPhase.Moved, 40, 60, 1.1), P(TouchPhase.Ended, 40, 60, 1.2) }, 2);
        Types(input, DsGestureType.Up);
        input.Poll(new[] { P(TouchPhase.Began, 20, 30, 2), P(TouchPhase.Ended, 20, 30, 2.1) }, 2);
        Types(input, DsGestureType.Down, DsGestureType.Up, DsGestureType.Tap);
    }

    static void Pinch()
    {
        var input = new DsInput();
        input.Poll(new[] {
            P(TouchPhase.Began, 100, 100, 1, 2),
            P(TouchPhase.Began, 300, 100, 1.01, 7),
            P(TouchPhase.Moved, 400, 100, 1.02, 7),
        }, 1);
        Types(input, DsGestureType.Down, DsGestureType.Up, DsGestureType.Pinch);
        Assert(Math.Abs(input.Gestures.Last().Scale - 1.5f) < 0.001f, "Incorrect pinch scale");
        input.Poll(new[] {
            P(TouchPhase.Ended, 100, 100, 1.1, 2),
            P(TouchPhase.Moved, 450, 100, 1.2, 7),
            P(TouchPhase.Ended, 450, 100, 1.3, 7),
        }, 1);
        Types(input);
    }

    static void DragAndFling()
    {
        var input = new DsInput();
        input.Poll(new[] {
            P(TouchPhase.Began, 100, 100, 1),
            P(TouchPhase.Moved, 300, 100, 1.05),
            P(TouchPhase.Ended, 300, 100, 1.06),
        }, 1);
        Types(input, DsGestureType.Down, DsGestureType.Drag, DsGestureType.Up, DsGestureType.Fling);
        input.Poll(new[] {
            P(TouchPhase.Began, 100, 100, 2),
            P(TouchPhase.Moved, 300, 100, 2.05),
            P(TouchPhase.Ended, 300, 100, 3),
        }, 1);
        Types(input, DsGestureType.Down, DsGestureType.Drag, DsGestureType.Up);
        input.Poll(new[] { P(TouchPhase.Began, 100, 100, 4), P(TouchPhase.Ended, 200, 100, 4.5) }, 1);
        Assert(input.Gestures.All(g => g.Type != DsGestureType.Tap), "Release movement became a tap");
    }

    static void ZoomSlider()
    {
        const float min = 0.25f, max = 6f;
        var slider = new DsZoomSlider(new Rect(1161, 12, DsZoomSlider.TrackWidth, 652), min, max);

        Assert(Math.Abs(slider.Position(1f) - 0.5f) < 1e-6f && slider.Zoom(0.5f) == 1f,
            "The framing the map opens at is not the middle of the slider");
        Assert(Math.Abs(slider.Zoom(0f) - min) < 1e-5f && Math.Abs(slider.Zoom(1f) - max) < 1e-4f,
            "The slider's ends are not the zoom limits");
        Assert(slider.Position(min * 0.5f) == 0f && slider.Position(max * 2f) == 1f &&
               slider.Position(0f) == 0.5f && slider.Position(float.NaN) == 0.5f,
            "An out-of-range zoom put the thumb off the track");
        float previous = 0f;
        for (int i = 0; i <= 100; i++)
        {
            float t = i / 100f, zoom = slider.Zoom(t);
            Assert(zoom > previous, "Zoom does not rise steadily up the slider");
            Assert(Math.Abs(slider.Position(zoom) - t) < 1e-4f, "Zoom and thumb position disagree");
            previous = zoom;
        }

        Rect thumb = slider.Thumb(1f);
        Assert(slider.Track.Contains(thumb.center) &&
               Math.Abs(thumb.center.y - slider.Track.center.y) <= 1f &&
               Math.Abs(thumb.center.x - slider.Track.center.x) <= 0.5f,
            "The thumb does not sit in the middle of the track at the default zoom");
        Assert(slider.Thumb(max).yMin >= slider.Track.yMin + DsZoomSlider.CapHeight &&
               slider.Thumb(min).yMax <= slider.Track.yMax - DsZoomSlider.CapHeight,
            "The thumb runs over the arrowheads");

        Assert(slider.Grab(thumb.center, 1f) && slider.Held, "The thumb could not be grabbed");
        Assert(slider.Drag(thumb.center) == 1f, "Touching the thumb changed the zoom");
        Assert(slider.Drag(thumb.center - new Vector2(0, 100)) > 1f, "Dragging up did not zoom in");
        Assert(slider.Drag(thumb.center + new Vector2(0, 100)) < 1f, "Dragging down did not zoom out");
        float zoomed = slider.Drag(thumb.center - new Vector2(0, 100));
        Assert(Math.Abs(slider.Thumb(zoomed).center.y - (thumb.center.y - 100)) <= 1f,
            "The thumb does not stay under the finger");
        Assert(Math.Abs(slider.Drag(new Vector2(thumb.center.x, -5000)) - max) < 1e-4f &&
               Math.Abs(slider.Drag(new Vector2(thumb.center.x, 5000)) - min) < 1e-5f,
            "Dragging past an end did not stop at the zoom limit");
        Assert(slider.Drag(thumb.center) == 1f, "Dragging back to the grab point did not restore the zoom");
        slider.Release();
        Assert(!slider.Held, "The slider stayed held after release");

        Vector2 track = new Vector2(slider.Hit.xMax - 1, slider.Track.yMin + 1);
        Assert(slider.Grab(track, 2f) && Math.Abs(slider.Drag(track) - 2f) < 1e-4f,
            "Grabbing the track away from the thumb jumped the zoom");
        Assert(slider.Drag(track - new Vector2(0, 50)) > 2f, "A drag from the track did not zoom");
        Assert(!slider.Grab(new Vector2(slider.Hit.xMin - 1, thumb.center.y), 1f) && !slider.Held,
            "A press beside the slider grabbed it");
        Assert(!slider.Grab(new Vector2(thumb.center.x, slider.Track.yMax + 1), 1f),
            "A press below the track grabbed the slider");
        Throws<ArgumentOutOfRangeException>(() => new DsZoomSlider(slider.Track, 1f, max));
        Throws<ArgumentOutOfRangeException>(() => new DsZoomSlider(slider.Track, min, 1f));
    }

    static void GamepadLegacyLatch()
    {
        var latch = new TapLatch.LegacyButtonLatch();
        latch.Init(false);
        TapLatch.RescueKind rescued;

        // Normal press, hold, and release: 0-frame lag and no synthetic rescue.
        Assert(!latch.Sample(1, false, false, false, false, out rescued) && rescued == TapLatch.RescueKind.None,
            "Idle button reported pressed");
        Assert(latch.Sample(2, true, true, false, false, out rescued) && rescued == TapLatch.RescueKind.None,
            "Normal press was delayed");
        Assert(latch.Sample(3, true, false, false, false, out rescued) && rescued == TapLatch.RescueKind.None,
            "Held button dropped early");
        Assert(!latch.Sample(4, false, false, true, false, out rescued) && rescued == TapLatch.RescueKind.None,
            "Normal release was delayed");

        // Reproduce the AYN Thor 120 fps trace (frames 54895..54975): Jump held,
        // physically released for 7 frames (59 ms) while AndroidGamepad stays
        // stuck high under stick MotionEvents, then pressed for 30 frames.
        latch.Init(false);
        for (int f = 100; f < 142; f++)
            Assert(latch.Sample(f, true, f == 100, false, false, out rescued), "First jump hold broke");
        for (int f = 142; f < 149; f++)
            Assert(!latch.Sample(f, false, false, f == 142, false, out rescued),
                "Release gap failed to override a stalled AndroidGamepad bit");
        for (int f = 149; f < 179; f++)
            Assert(latch.Sample(f, true, f == 149, false, false, out rescued), "Second jump was swallowed");
        Assert(!latch.Sample(179, false, false, true, false, out rescued), "Second jump release lagged");

        // Sub-frame tap from rest: pressed for one frame, never double-fires.
        Assert(latch.Sample(200, false, true, true, false, out rescued) && rescued == TapLatch.RescueKind.Tap,
            "Sub-frame tap was lost");
        Assert(!latch.Sample(201, false, false, false, false, out rescued) && rescued == TapLatch.RescueKind.None,
            "Sub-frame tap double-fired on the next frame");
        Assert(!latch.Sample(202, false, false, false, false, out rescued),
            "Sub-frame tap left state behind");

        // Back-to-back sub-frame tap on frame 210 followed immediately by a new
        // press on frame 211: must insert a 1-frame release gap instead of
        // merging both taps into one continuous hold.
        Assert(latch.Sample(210, false, true, true, false, out rescued) && rescued == TapLatch.RescueKind.Tap,
            "First back-to-back tap was lost");
        Assert(!latch.Sample(211, true, true, false, false, out rescued) && rescued == TapLatch.RescueKind.Repress,
            "Immediate second press did not get a release edge");
        // Multiple Dynamic updates within frame 211 must not consume PendingPress early.
        Assert(!latch.Sample(211, true, true, false, false, out rescued) && latch.PendingPress,
            "A second Dynamic update in the same frame advanced the state machine twice");
        Assert(latch.Sample(212, true, false, false, false, out rescued),
            "Deferred re-press did not fire on the next frame");
        Assert(!latch.Sample(213, false, false, true, false, out rescued),
            "Hold after deferred re-press did not release cleanly");

        // Same-frame release + re-press while held, even when the second tap
        // already ends during the very next frame: true -> false -> true -> false.
        Assert(latch.Sample(300, true, true, false, false, out rescued), "Initial press missing");
        Assert(!latch.Sample(301, true, true, true, false, out rescued) && rescued == TapLatch.RescueKind.Repress,
            "Same-frame release+repress did not show a release frame");
        Assert(latch.Sample(302, false, false, true, false, out rescued),
            "Short second tap after a same-frame re-press was swallowed");
        Assert(!latch.Sample(303, false, false, false, false, out rescued),
            "Short second tap stayed stuck after its 1-frame press");

        // Long hitch / activity suspend flush clears stale PendingPress.
        Assert(latch.Sample(400, true, true, false, false, out rescued), "Pre-hitch press missing");
        Assert(!latch.Sample(401, true, true, true, false, out rescued) && latch.PendingPress,
            "Pre-hitch PendingPress not armed");
        Assert(!latch.Sample(402, false, false, false, true, out rescued) && !latch.PendingPress,
            "Flush after suspend fired a stale PendingPress");
    }

    static void GamepadEventLatch()
    {
        var latch = new TapLatch.EventButtonLatch();
        latch.Init(false);
        bool value;
        TapLatch.RescueKind rescued;

        // Sub-frame tap from rest: down + up in one frame -> forced true for 1 frame.
        Assert(!latch.BeginFrame(out value), "Idle BeginFrame requested a restore");
        latch.OnEvent(true);
        latch.OnEvent(false);
        Assert(latch.EndUpdate(out value, out rescued) && value && rescued == TapLatch.RescueKind.Tap,
            "Event latch lost a sub-frame tap");
        Assert(latch.BeginFrame(out value) && !value,
            "Event latch did not restore physical released state after tap");
        Assert(!latch.EndUpdate(out value, out rescued),
            "Quiet frame after tap triggered another force");

        // Regression test for the post-Forced AtStart bug:
        //   Frame N-1: held (true)
        //   Frame N:   up + down (forces false for Frame N)
        //   Frame N+1: up arrives (second tap was <1 frame) -> must force true,
        //              NOT skip because AtStart was overwritten with Physical!
        latch.Init(true);
        Assert(!latch.BeginFrame(out _), "Held BeginFrame requested a restore");
        latch.OnEvent(false);
        latch.OnEvent(true);
        Assert(latch.EndUpdate(out value, out rescued) && !value && rescued == TapLatch.RescueKind.Repress,
            "Event latch did not force a release frame on quick re-press");

        // Frame N+1: restore Physical (true), then receive the short second tap's UP.
        Assert(latch.BeginFrame(out value) && value && !latch.AtStart,
            "BeginFrame forgot that the game saw false on the forced release frame");
        latch.OnEvent(false);
        Assert(latch.EndUpdate(out value, out rescued) && value && rescued == TapLatch.RescueKind.Tap,
            "Event latch swallowed a short second tap after a forced release");

        // Frame N+2: restore Physical (false) and stay quiet.
        Assert(latch.BeginFrame(out value) && !value && latch.AtStart,
            "Event latch did not restore false after rescuing the short second tap");
        Assert(!latch.EndUpdate(out _, out _), "Quiet frame after short second tap forced again");
    }

    static void GamepadSlotResolution()
    {
        Assert(TapLatch.AndroidButtonOffsets.SequenceEqual(new[] { 0, 1, 2, 3, 4, 5, 8, 9, 10, 11 }),
            "Android button offsets drifted from libunity.so's s_GenricKeyMapping");

        var keys = new KeyCode[4];

        // Single handheld controller: unambiguous KeyCode.JoystickButton0 even
        // before Android lazily populates GetJoystickNames() or beside a virtual mouse.
        TapLatch.ResolveLegacyBaseKeys(new[] { "Odin Controller" }, Array.Empty<string>(), keys);
        Assert(keys[0] == KeyCode.JoystickButton0, "Single controller did not bind JoystickButton0 at boot");
        TapLatch.ResolveLegacyBaseKeys(
            new[] { "Odin Controller" },
            new[] { "ODIN Station Virtual Mouse", "Odin Controller" },
            keys);
        Assert(keys[0] == KeyCode.JoystickButton0, "Virtual mouse entry disturbed single-pad binding");

        // Docked handheld: built-in pad idle (not in GetJoystickNames() yet) +
        // active Bluetooth Xbox pad -> zero cross-talk onto the idle pad.
        TapLatch.ResolveLegacyBaseKeys(
            new[] { "Odin Controller", "Xbox Wireless Controller" },
            new[] { "Xbox Wireless Controller" },
            keys);
        Assert(keys[0] == KeyCode.None && keys[1] == KeyCode.Joystick1Button0,
            "Docked Bluetooth controller leaked onto idle built-in pad");

        // Built-in pad wakes up on slot 2 -> dedicated per-device slots.
        TapLatch.ResolveLegacyBaseKeys(
            new[] { "Odin Controller", "Xbox Wireless Controller" },
            new[] { "Xbox Wireless Controller", "Odin Controller" },
            keys);
        Assert(keys[0] == KeyCode.Joystick2Button0 && keys[1] == KeyCode.Joystick1Button0,
            "Woken built-in pad did not claim its own joystick slot");

        // Two identically named Bluetooth controllers with gaps in GetJoystickNames().
        TapLatch.ResolveLegacyBaseKeys(
            new[] { "Wireless Controller", "Wireless Controller" },
            new[] { "", "Wireless Controller", "ODIN Station Virtual Mouse", "Wireless Controller" },
            keys);
        Assert(keys[0] == KeyCode.Joystick2Button0 && keys[1] == KeyCode.Joystick4Button0,
            "Identically named controllers collided on the same joystick slot");

        Throws<ArgumentNullException>(() => TapLatch.ResolveLegacyBaseKeys(null, null, keys));
        Throws<ArgumentException>(() => TapLatch.ResolveLegacyBaseKeys(new[] { "A", "B" }, null, new KeyCode[1]));
    }
}

// Only the scene-dependent lookup is replaced. The tests execute the actual
// gesture recognizer and coordinate mapping against Unity's managed types.
public static class DsPresentation
{
    public static int PanelW => 1240;
    public static int PanelH => 1080;
    public static Vector2 LayoutSize { get; set; } = new Vector2(1240, 1080);
    public static Vector2 FromSurface(Vector2 point) =>
        DsTouch.MapToCanvas(point, new Vector2(1240, 1080), 1080);
}
