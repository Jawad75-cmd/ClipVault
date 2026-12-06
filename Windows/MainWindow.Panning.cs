using System;
using System.Diagnostics;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Documents;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Animation;

namespace ClipVault
{
    public partial class MainWindow
    {
        private ScrollViewer? mousePanViewer;
        private MouseButton? stoppedPanButton;
        private Point mousePanAnchor;
        private long mousePanLastTick;
        private double mousePanVelocity, mousePanPosition;
        private Cursor? previousPanCursor;
        private AdornerLayer? mousePanLayer;
        private PanAnchorAdorner? mousePanAdorner;
        private static readonly DependencyProperty MousePanClockProperty = DependencyProperty.Register(
            "MousePanClock", typeof(double), typeof(MainWindow), new PropertyMetadata(0d, OnMousePanClock));

        private bool HandlePanMouseDown(MouseButtonEventArgs e)
        {
            if (mousePanViewer != null) { StopMousePan(); stoppedPanButton = e.ChangedButton; e.Handled = true; return true; }
            if (e.ChangedButton != MouseButton.Middle || dragLayoutActive || pendingDialog != null) return false;
            var viewer = FindAncestor<ScrollViewer>(e.OriginalSource as DependencyObject);
            if (viewer == null || viewer.ScrollableHeight <= 0) return false;
            StopSmoothScroll(); CancelSweepSelection();
            mousePanViewer = viewer; mousePanAnchor = e.GetPosition(viewer);
            mousePanPosition = viewer.VerticalOffset; mousePanVelocity = 0;
            mousePanLastTick = Stopwatch.GetTimestamp(); previousPanCursor = Mouse.OverrideCursor;
            Mouse.OverrideCursor = Cursors.ScrollNS;
            mousePanLayer = AdornerLayer.GetAdornerLayer(viewer);
            if (mousePanLayer != null)
            {
                mousePanAdorner = new PanAnchorAdorner(viewer, mousePanAnchor);
                mousePanLayer.Add(mousePanAdorner);
            }
            if (!Mouse.Capture(viewer, CaptureMode.SubTree)) { StopMousePan(); return false; }
            BeginAnimation(MousePanClockProperty, new DoubleAnimation(0, 1, TimeSpan.FromMinutes(30)));
            e.Handled = true; return true;
        }
        private static double MousePanSpeed(double distance)
        {
            double excess = Math.Max(0, Math.Abs(distance) - 12);
            return Math.Sign(distance) * Math.Min(1800, excess * 3 + excess * excess * .045);
        }
        private void HandlePanMouseUp(MouseButtonEventArgs e)
        {
            if (stoppedPanButton != e.ChangedButton) return;
            stoppedPanButton = null; e.Handled = true;
        }
        private static void OnMousePanClock(DependencyObject sender, DependencyPropertyChangedEventArgs e)
        { if (sender is MainWindow window) window.AdvanceMousePan(); }
        private void AdvanceMousePan()
        {
            var viewer = mousePanViewer;
            if (viewer == null) return;
            if (!IsVisible || !IsActive || !ReferenceEquals(Mouse.Captured, viewer)) { StopMousePan(); return; }
            long now = Stopwatch.GetTimestamp();
            double dt = Math.Clamp((now - mousePanLastTick) / (double)Stopwatch.Frequency, 0, .05); mousePanLastTick = now;
            double speed = MousePanSpeed(Mouse.GetPosition(viewer).Y - mousePanAnchor.Y);
            mousePanVelocity += (speed - mousePanVelocity) * (1 - Math.Exp(-dt / .07));
            mousePanPosition = Math.Clamp(mousePanPosition + mousePanVelocity * dt, 0, viewer.ScrollableHeight);
            viewer.ScrollToVerticalOffset(mousePanPosition);
            Mouse.OverrideCursor = Math.Abs(speed) < 1 ? Cursors.ScrollNS : speed > 0 ? Cursors.ScrollS : Cursors.ScrollN;
        }
        private void StopMousePan()
        {
            if (mousePanViewer == null) return;
            var previous = mousePanViewer; mousePanViewer = null;
            BeginAnimation(MousePanClockProperty, null);
            if (ReferenceEquals(Mouse.Captured, previous)) Mouse.Capture(null);
            Mouse.OverrideCursor = previousPanCursor;
            if (mousePanLayer != null && mousePanAdorner != null) mousePanLayer.Remove(mousePanAdorner);
            mousePanLayer = null; mousePanAdorner = null; mousePanVelocity = 0;
        }
        private sealed class PanAnchorAdorner : Adorner
        {
            private readonly Point anchor;
            public PanAnchorAdorner(UIElement viewer, Point point) : base(viewer) { anchor = point; IsHitTestVisible = false; }
            protected override void OnRender(DrawingContext dc)
            {
                var pen = new Pen(Brushes.White, 1.4);
                dc.DrawEllipse(new SolidColorBrush(Color.FromArgb(220, 45, 40, 62)), pen, anchor, 13, 13);
                dc.DrawLine(pen, new Point(anchor.X-3,anchor.Y-5), new Point(anchor.X,anchor.Y-8));
                dc.DrawLine(pen, new Point(anchor.X,anchor.Y-8), new Point(anchor.X+3,anchor.Y-5));
                dc.DrawEllipse(Brushes.White,null,anchor,1.5,1.5);
                dc.DrawLine(pen, new Point(anchor.X-3,anchor.Y+5), new Point(anchor.X,anchor.Y+8));
                dc.DrawLine(pen, new Point(anchor.X,anchor.Y+8), new Point(anchor.X+3,anchor.Y+5));
            }
        }
    }
}
