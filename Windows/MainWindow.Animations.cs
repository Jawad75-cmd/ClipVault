using System;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Animation;

namespace ClipVault
{
    public partial class MainWindow
    {
        private bool transferPopupOpen;
        private int transferPopupAnimationVersion;
        private bool transferActivityAnimating;

        private static int MouseNavigationDirection(MouseButton button) => button == MouseButton.XButton2 ? -1 : 1;

        private static HistoryTab CycleHistoryTab(HistoryTab tab, int direction)
        {
            int count = Enum.GetValues<HistoryTab>().Length;
            return (HistoryTab)(((int)tab + direction % count + count) % count);
        }

        private static ScaleTransform NavigationScale(Button button)
        {
            if (button.RenderTransform is not ScaleTransform scale)
            {
                scale = new ScaleTransform(1, 1);
                button.RenderTransform = scale;
                button.RenderTransformOrigin = new Point(.5, .5);
            }
            return scale;
        }

        private void SidebarButton_MouseEnter(object sender, MouseEventArgs e)
        {
            if (sender is Button button) AnimateNavigationHover(button, 1.04);
        }

        private void SidebarButton_MouseLeave(object sender, MouseEventArgs e)
        {
            if (sender is Button button) AnimateNavigationHover(button, 1);
        }

        private static void AnimateNavigationHover(Button button, double target)
        {
            var scale = NavigationScale(button);
            scale.BeginAnimation(ScaleTransform.ScaleXProperty, MakeEaseAnimation(scale.ScaleX, target, 150));
            scale.BeginAnimation(ScaleTransform.ScaleYProperty, MakeEaseAnimation(scale.ScaleY, target, 150));
        }

        private static void PulseNavigationButton(Button button)
        {
            var scale = NavigationScale(button);
            double resting = button.IsMouseOver ? 1.04 : 1;
            DoubleAnimationUsingKeyFrames Bounce(double current)
            {
                var animation = new DoubleAnimationUsingKeyFrames();
                animation.KeyFrames.Add(new EasingDoubleKeyFrame(current, KeyTime.FromTimeSpan(TimeSpan.Zero)));
                animation.KeyFrames.Add(new EasingDoubleKeyFrame(.92, KeyTime.FromTimeSpan(TimeSpan.FromMilliseconds(75)),
                    new CubicEase { EasingMode = EasingMode.EaseOut }));
                animation.KeyFrames.Add(new EasingDoubleKeyFrame(1.055, KeyTime.FromTimeSpan(TimeSpan.FromMilliseconds(165)),
                    new CubicEase { EasingMode = EasingMode.EaseOut }));
                animation.KeyFrames.Add(new EasingDoubleKeyFrame(resting, KeyTime.FromTimeSpan(TimeSpan.FromMilliseconds(270)),
                    new CubicEase { EasingMode = EasingMode.EaseOut }));
                return animation;
            }
            // Replace the current clocks so repeated clicks always replay feedback.
            scale.BeginAnimation(ScaleTransform.ScaleXProperty, Bounce(scale.ScaleX));
            scale.BeginAnimation(ScaleTransform.ScaleYProperty, Bounce(scale.ScaleY));
        }

        private void SetTransferPopupOpen(bool open)
        {
            if (exitRequested || TransferPopup == null) return;
            if (transferPopupOpen == open) return;
            if (open && isSettingsOpen) ToggleSettings(false);
            if (open && searchPanelOpen) ToggleSearchPanel(false);
            if (open && previewOpen) ClosePreview();
            if (open && PairingResultPanel.Visibility == Visibility.Visible) ClosePairingQr();
            if (open && PeerManageOverlay.Visibility == Visibility.Visible)
                AnimateOverlay(PeerManageOverlay, PeerManagerCard, false);
            StopMousePan();
            StopSmoothScroll();
            StopBackToTop();
            CancelSweepSelection();
            bool visible = TransferPopup.Visibility == Visibility.Visible;
            double from = visible ? TransferPopup.Opacity : 0;
            transferPopupOpen = open;
            int version = ++transferPopupAnimationVersion;
            TransferPopupScale.ScaleX = TransferPopupScale.ScaleY = 1;
            // Keep the history viewport measured so returning to its tab retains
            // its scroll position and selection while Transfers owns the page.
            HistoryHost.Visibility = open || isSettingsOpen ? Visibility.Hidden : Visibility.Visible;
            SettingsPanel.Visibility = isSettingsOpen ? Visibility.Visible : Visibility.Collapsed;
            TransferPopup.IsHitTestVisible = open;
            if (open)
            {
                TransferPopup.Visibility = Visibility.Visible;
                UpdateTransferDirection();
            }
            RefreshTabAppearance();
            RefreshBackToTopButton();
            if (!open && !visible) return;
            var fade = MakeEaseAnimation(from, open ? 1 : 0, open ? 200 : 160);
            if (!open) fade.Completed += (_, _) => FinishTransferPopupClose(version);
            TransferPopup.BeginAnimation(OpacityProperty, fade);
            TransferPopupOffset.BeginAnimation(TranslateTransform.YProperty,
                MakeEaseAnimation(visible ? TransferPopupOffset.Y : 8, open ? 0 : 8, open ? 200 : 160));
        }

        private void FinishTransferPopupClose(int version)
        {
            if (version == transferPopupAnimationVersion && !transferPopupOpen)
                TransferPopup.Visibility = Visibility.Collapsed;
        }

        private void SetTransferActivityAnimation(bool active)
        {
            if (TransferArrowRotation == null || active == transferActivityAnimating) return;
            transferActivityAnimating = active;
            if (active)
                TransferArrowRotation.BeginAnimation(RotateTransform.AngleProperty,
                    new DoubleAnimation(0, 360, TimeSpan.FromMilliseconds(1350)) { RepeatBehavior = RepeatBehavior.Forever });
            else
                TransferArrowRotation.BeginAnimation(RotateTransform.AngleProperty,
                    MakeEaseAnimation(TransferArrowRotation.Angle, 360, 240));
        }

        private void StopTransferAnimations()
        {
            ++transferPopupAnimationVersion;
            transferPopupOpen = false;
            TransferPopup.BeginAnimation(OpacityProperty, null);
            TransferPopupScale.BeginAnimation(ScaleTransform.ScaleXProperty, null);
            TransferPopupScale.BeginAnimation(ScaleTransform.ScaleYProperty, null);
            TransferPopupOffset.BeginAnimation(TranslateTransform.YProperty, null);
            TransferArrowRotation.BeginAnimation(RotateTransform.AngleProperty, null);
            TransferForceSyncRotation.BeginAnimation(RotateTransform.AngleProperty, null);
            TransferIndicators.BeginAnimation(OpacityProperty,null);
            TransferGlyphScale.BeginAnimation(ScaleTransform.ScaleXProperty,null);
            TransferGlyphScale.BeginAnimation(ScaleTransform.ScaleYProperty,null);
            TransferGlyphOffset.BeginAnimation(TranslateTransform.YProperty,null);
        }
    }
}
