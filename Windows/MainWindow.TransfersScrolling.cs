using System;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Threading;

namespace ClipVault
{
    public partial class MainWindow
    {
        public static readonly DependencyProperty TransferScrollHintOpacityProperty = DependencyProperty.Register(
            nameof(TransferScrollHintOpacity), typeof(double), typeof(MainWindow), new PropertyMetadata(0d));
        public double TransferScrollHintOpacity { get => (double)GetValue(TransferScrollHintOpacityProperty); set => SetValue(TransferScrollHintOpacityProperty,value); }
        private readonly DispatcherTimer transferScrollHintTimer = new() { Interval = TimeSpan.FromMilliseconds(950) };
        private bool transferScrollHintInitialized;

        private void TransferScrollViewer_Loaded(object sender, RoutedEventArgs e)
        {
            if (!transferScrollHintInitialized) {
                transferScrollHintInitialized=true;
                transferScrollHintTimer.Tick += (_,_) => {
                    if (TransferScrollViewer.IsMouseCaptureWithin) return;
                    transferScrollHintTimer.Stop();
                    BeginAnimation(TransferScrollHintOpacityProperty,MakeEaseAnimation(TransferScrollHintOpacity,0,SystemParameters.ClientAreaAnimation?220:0));
                };
            }
            RevealTransferScrollbar();
        }
        private void RevealTransferScrollbar()
        {
            if (TransferScrollViewer == null || !TransferScrollViewer.IsVisible) return;
            BeginAnimation(TransferScrollHintOpacityProperty,MakeEaseAnimation(TransferScrollHintOpacity,1,SystemParameters.ClientAreaAnimation?120:0));
            transferScrollHintTimer.Stop(); transferScrollHintTimer.Start();
        }
        private void TransferScrollbar_MouseActivity(object sender, MouseEventArgs e) => RevealTransferScrollbar();
        private void TransferScrollViewer_PreviewMouseWheel(object sender, MouseWheelEventArgs e)
        {
            RevealTransferScrollbar();
            SettingsScrollViewer_PreviewMouseWheel(sender,e); // Reuse the existing wheel spring unchanged.
        }
        private void TransferScrollViewer_PreviewMouseDown(object sender, MouseButtonEventArgs e)
        {
            DependencyObject? node=e.OriginalSource as DependencyObject;
            while(node!=null && node!=TransferScrollViewer) {
                if(node is ScrollBar) { StopTransferScrollMotion(); RevealTransferScrollbar(); break; }
                node=node is Visual?VisualTreeHelper.GetParent(node):(node as FrameworkContentElement)?.Parent;
            }
        }
        private void StopTransferScrollMotion()
        {
            if(ReferenceEquals(activeSmoothScrollViewer,TransferScrollViewer)) StopSmoothScroll();
        }
        private void TransferScrollViewer_IsVisibleChanged(object sender,DependencyPropertyChangedEventArgs e)
        {
            if(e.NewValue is true) { RevealTransferScrollbar(); return; }
            transferScrollHintTimer.Stop();
            BeginAnimation(TransferScrollHintOpacityProperty,null); TransferScrollHintOpacity=0;
            StopTransferScrollMotion();
        }
    }
}
