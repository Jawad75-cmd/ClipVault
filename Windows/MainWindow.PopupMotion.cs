using System;
using System.Linq;
using System.Collections.Generic;
using System.Windows;
using System.Windows.Media;

namespace ClipVault
{
    public partial class MainWindow
    {
        private readonly Dictionary<FrameworkElement, int> overlayTransitions = new();

        private void AnimateOverlay(FrameworkElement overlay, FrameworkElement card, bool open, Action? onClosed = null)
        {
            int version = overlayTransitions.GetValueOrDefault(overlay) + 1;
            overlayTransitions[overlay] = version;
            bool visible = overlay.Visibility == Visibility.Visible;
            var scale = card.RenderTransform as ScaleTransform ?? new ScaleTransform(.95, .95);
            card.RenderTransform = scale;
            card.RenderTransformOrigin = new Point(.5, .5);
            double start = visible ? scale.ScaleX : .95;
            var fade = MakeEaseAnimation(visible ? overlay.Opacity : 0, open ? 1 : 0, open ? 210 : 170);
            if (open)
            {
                overlay.Visibility = Visibility.Visible;
                fade.Completed += (_, _) =>
                {
                    if (overlayTransitions.GetValueOrDefault(overlay) != version) return;
                    overlay.BeginAnimation(OpacityProperty, null);
                    overlay.Opacity = 1;
                    scale.BeginAnimation(ScaleTransform.ScaleXProperty, null);
                    scale.BeginAnimation(ScaleTransform.ScaleYProperty, null);
                    scale.ScaleX = scale.ScaleY = 1;
                };
            }
            else fade.Completed += (_, _) =>
            {
                if (overlayTransitions.GetValueOrDefault(overlay) != version) return;
                overlay.Visibility = Visibility.Collapsed;
                onClosed?.Invoke();
            };
            overlay.BeginAnimation(OpacityProperty, fade);
            scale.BeginAnimation(ScaleTransform.ScaleXProperty, MakeEaseAnimation(start, open ? 1 : .95, open ? 210 : 170));
            scale.BeginAnimation(ScaleTransform.ScaleYProperty, MakeEaseAnimation(start, open ? 1 : .95, open ? 210 : 170));
        }

        private bool IsPopupNavigationBlocked() =>
            PairingResultPanel?.Visibility == Visibility.Visible || PeerManageOverlay?.Visibility == Visibility.Visible || DialogOverlay?.Visibility == Visibility.Visible ||
            PreviewOverlay?.Visibility == Visibility.Visible || previewOpen || dragLayoutActive;
        private bool? transferIndicatorsShown;
        private void RefreshTransferLauncherAppearance(bool running)
        {
            if(TransferIndicators==null || TransferGlyphScale==null || TransferGlyphOffset==null)return;
            if(running && !HasActiveTransfers && !transferVisuals.Values.Any(x=>x.Total>0))TransferFloatingPercent.Text="…";
            if(transferIndicatorsShown==running)return;
            transferIndicatorsShown=running;
            TransferIndicators.BeginAnimation(OpacityProperty,MakeEaseAnimation(TransferIndicators.Opacity,running?1:0,220));
            TransferGlyphScale.BeginAnimation(ScaleTransform.ScaleXProperty,MakeEaseAnimation(TransferGlyphScale.ScaleX,running?1:1.3,240));
            TransferGlyphScale.BeginAnimation(ScaleTransform.ScaleYProperty,MakeEaseAnimation(TransferGlyphScale.ScaleY,running?1:1.3,240));
            TransferGlyphOffset.BeginAnimation(TranslateTransform.YProperty,MakeEaseAnimation(TransferGlyphOffset.Y,running?-8.5:0,240));
        }
    }
}
