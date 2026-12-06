using System;
using System.Collections.Generic;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Animation;

namespace ClipVault
{
    public partial class MainWindow
    {
        private bool forceSyncRunning;
        private bool forceSyncSpinning;

        private static void SampleTransferSpeed(TransferVisual transfer, long bytes, TimeSpan elapsed, string stage)
        {
            if (stage != "active") { transfer.BytesPerSecond = 0; return; }
            double now = Math.Max(0, elapsed.TotalSeconds);
            double seconds = now - transfer.SpeedSampleSeconds;
            if (seconds < .05) return;
            double rate = Math.Max(0, bytes - transfer.SpeedSampleBytes) / seconds;
            double blend = 1 - Math.Exp(-seconds / .6);
            transfer.BytesPerSecond = transfer.BytesPerSecond <= 0 ? rate
                : transfer.BytesPerSecond + blend * (rate - transfer.BytesPerSecond);
            transfer.SpeedSampleSeconds = now;
            transfer.SpeedSampleBytes = Math.Max(transfer.SpeedSampleBytes, bytes);
        }

        private void RefreshForceSyncState()
        {
            if (TransferForceSyncButton == null) return;
            bool running = forceSyncRunning || peerSyncBusy || activePeerSessions > 0 || HasActiveTransfers;
            SetTransferActivityAnimation(running);
            RefreshTransferLauncherAppearance(running);
            bool available = peerSync?.PeerCount > 0;
            TransferForceSyncButton.IsEnabled = available && !running;
            TransferForceSyncButton.ToolTip = available
                ? T("Sync now and retry stopped transfers", "المزامنة الآن وإعادة محاولة العمليات المتوقفة")
                : T("Pair a device first", "اربط جهازًا أولًا");
            TransferForceSyncLabel.Text = running ? T("Syncing…", "جارٍ المزامنة…") : T("Force sync", "مزامنة الآن");
            if (running == forceSyncSpinning) return;
            forceSyncSpinning = running;
            if (running)
                TransferForceSyncRotation.BeginAnimation(RotateTransform.AngleProperty,
                    new DoubleAnimation(0, 360, TimeSpan.FromMilliseconds(950)) { RepeatBehavior = RepeatBehavior.Forever });
            else
            {
                TransferForceSyncRotation.BeginAnimation(RotateTransform.AngleProperty, null);
                TransferForceSyncRotation.Angle = 0;
            }
        }

        private async void TransferForceSyncButton_Click(object sender, RoutedEventArgs e)
        {
            if (forceSyncRunning || peerSyncBusy || activePeerSessions > 0 || HasActiveTransfers) return;
            bool devices = peerSync?.PeerCount > 0;
            if (!devices) return;
            PulseNavigationButton(TransferForceSyncButton);
            forceSyncRunning = true;
            RefreshForceSyncState();
            try
            {
                var work = new List<Task>();
                if (devices) work.Add(SyncPairedDevicesAsync(true));
                await Task.WhenAll(work);
            }
            catch (Exception ex) { QueueSyncNotice("Sync", false, 0, 0, ex.Message, manual: true); }
            finally { forceSyncRunning = false; RefreshForceSyncState(); }
        }
    }
}
