using System;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Animation;

namespace ClipVault
{
    public partial class MainWindow
    {
        private bool backToTopShown;
        private int backToTopVisibilityVersion;
        private ScrollViewer? backToTopViewer;
        private HistoryTab backToTopTab;
        private static readonly DependencyProperty BackToTopOffsetProperty = DependencyProperty.Register(
            "BackToTopOffset", typeof(double), typeof(MainWindow),
            new PropertyMetadata(0d, (sender, args) =>
            {
                var window = (MainWindow)sender;
                var viewer = window.backToTopViewer;
                if (viewer == null) return;
                if (window.exitRequested || window.isSettingsOpen || window.transferPopupOpen ||
                    window.dragLayoutActive || window.mousePanViewer != null || window.currentTab != window.backToTopTab ||
                    !ReferenceEquals(viewer, window.historyScrollViewer))
                { window.StopBackToTop(); return; }
                viewer.ScrollToVerticalOffset(Math.Clamp((double)args.NewValue, 0, viewer.ScrollableHeight));
            }));

        private void HistoryHost_LayoutUpdated(object? sender, EventArgs e)
        {
            if (backToTopShown) PositionBackToTopButton();
        }
        private void PositionBackToTopButton()
        {
            if (!HistoryHost.IsLoaded || ScaleHost.ActualWidth <= 0 || ScaleHost.ActualHeight <= 0) return;
            // Anchor to the content corner in physical window coordinates, outside the item actions.
            var corner = HistoryHost.TranslatePoint(new Point(HistoryHost.ActualWidth, HistoryHost.ActualHeight), ScaleHost);
            var otherCorner = HistoryHost.TranslatePoint(new Point(0, HistoryHost.ActualHeight), ScaleHost);
            // These points include the mirrored layout and interface scale. The
            // overlay itself uses physical coordinates outside AppRoot.
            corner.X = IsArabic ? Math.Min(corner.X, otherCorner.X) : Math.Max(corner.X, otherCorner.X);
            double x = Math.Clamp(corner.X - BackToTopButton.Width / 2, 6, Math.Max(6, ScaleHost.ActualWidth - BackToTopButton.Width - 6));
            double y = Math.Clamp(corner.Y - BackToTopButton.Height / 2, 6, Math.Max(6, ScaleHost.ActualHeight - BackToTopButton.Height - 14));
            var margin = new Thickness(x, y, 0, 0);
            if (BackToTopButton.Margin != margin) BackToTopButton.Margin = margin;
        }

        private void RefreshBackToTopButton()
        {
            if (BackToTopButton == null) return;
            historyScrollViewer ??= FindScrollViewer(HistoryList);
            var viewer = historyScrollViewer;
            bool show = !isSettingsOpen && !transferPopupOpen && DialogOverlay.Visibility != Visibility.Visible && !tabTransitionPending &&
                viewer != null && viewer.VerticalOffset > Math.Max(240, viewer.ViewportHeight / 2);
            if (show == backToTopShown) return;
            backToTopShown = show;
            int version = ++backToTopVisibilityVersion;
            BackToTopButton.IsHitTestVisible = show;
            if (show) { PositionBackToTopButton(); BackToTopButton.Visibility = Visibility.Visible; }
            var offset = (TranslateTransform)BackToTopButton.RenderTransform;
            double opacity = BackToTopButton.Opacity;
            var fade = MakeEaseAnimation(opacity, show ? 1 : 0, show ? 180 : 160);
            if (!SystemParameters.ClientAreaAnimation) fade.Duration = TimeSpan.Zero;
            if (!show) fade.Completed += (_, _) =>
            {
                if (version == backToTopVisibilityVersion && !backToTopShown)
                    BackToTopButton.Visibility = Visibility.Collapsed;
            };
            BackToTopButton.BeginAnimation(OpacityProperty, fade);
            var movement = MakeEaseAnimation(offset.Y, show ? 0 : 8, show ? 180 : 160);
            if (!SystemParameters.ClientAreaAnimation) movement.Duration = TimeSpan.Zero;
            offset.BeginAnimation(TranslateTransform.YProperty, movement);
        }

        private void BackToTopButton_Click(object sender, RoutedEventArgs e)
        {
            if (dragLayoutActive || isSettingsOpen || transferPopupOpen || tabTransitionPending) return;
            StopMousePan(); StopSmoothScroll(); StopBackToTop();
            historyScrollViewer ??= FindScrollViewer(HistoryList);
            var viewer = historyScrollViewer;
            if (viewer == null || viewer.VerticalOffset <= 0) return;
            // Independent of the wheel spring: user input can cancel this one-shot motion.
            if (!SystemParameters.ClientAreaAnimation) { viewer.ScrollToTop(); return; }
            var glyphScale = (ScaleTransform)BackToTopGlyph.RenderTransform;
            glyphScale.BeginAnimation(ScaleTransform.ScaleXProperty, MakeEaseAnimation(.92, 1, 180));
            glyphScale.BeginAnimation(ScaleTransform.ScaleYProperty, MakeEaseAnimation(.92, 1, 180));
            backToTopTab = currentTab;
            SetValue(BackToTopOffsetProperty, viewer.VerticalOffset);
            backToTopViewer = viewer;
            var scroll = MakeEaseAnimation(viewer.VerticalOffset, 0,
                (int)Math.Clamp(320 + viewer.VerticalOffset / 12, 320, 650));
            scroll.Completed += (_, _) =>
            {
                if (!ReferenceEquals(backToTopViewer, viewer)) return;
                StopBackToTop();
                viewer.ScrollToTop();
                RefreshBackToTopButton();
            };
            BeginAnimation(BackToTopOffsetProperty, scroll);
        }

        private void StopBackToTop()
        {
            if (backToTopViewer == null) return;
            backToTopViewer = null;
            BeginAnimation(BackToTopOffsetProperty, null);
        }
    }
}
