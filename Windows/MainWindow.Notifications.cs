using System;
using System.Collections.Generic;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Threading;

namespace ClipVault
{
    public partial class MainWindow
    {
        private readonly DispatcherTimer completionBatchTimer = new() { Interval = TimeSpan.FromMilliseconds(400) };
        private readonly DispatcherTimer completionHideTimer = new() { Interval = TimeSpan.FromSeconds(4) };
        private readonly Dictionary<string, DateTime> completionFailureTimes = new();
        private bool completionPending;
        private bool completionFailed;
        private int completionItems;
        private int completionSent;
        private int completionReceived;
        private string completionError = "";
        private bool completionNoticeOpen;
        private int completionNoticeAnimationVersion;

        private void ShowPeerTransfer(PeerSyncService.TransferProgress progress)
        {
            if (!Dispatcher.CheckAccess()) { Dispatcher.BeginInvoke(new Action(() => ShowPeerTransfer(progress))); return; }
            TrackPeerTransfer(progress);
        }

        // Direct device sync reports completed sessions here. Progress callbacks
        // never announce success while another file in the same sync is pending.
        private void QueueSyncNotice(string method, bool succeeded, int sent, int received,
            string error = "", bool manual = false)
        {
            if (exitRequested || Dispatcher.HasShutdownStarted) return;
            if (!Dispatcher.CheckAccess())
            {
                Dispatcher.BeginInvoke(new Action(() => QueueSyncNotice(method, succeeded, sent, received, error, manual)));
                return;
            }
            sent = Math.Max(0, sent); received = Math.Max(0, received);
            if (succeeded && sent == 0 && received == 0 && !manual) return;
            if (!succeeded && !manual && completionFailureTimes.TryGetValue(method, out var last) &&
                DateTime.UtcNow - last < TimeSpan.FromMinutes(5)) return;
            if (!succeeded) completionFailureTimes[method] = DateTime.UtcNow;
            completionPending = true;
            completionFailed |= !succeeded;
            completionItems += sent + received;
            completionSent += sent; completionReceived += received;
            if (!succeeded && !string.IsNullOrWhiteSpace(error) &&
                !Array.Exists(completionError.Split('\n'), line => line == error))
                completionError += (completionError.Length > 0 ? "\n" : "") + error;
            completionBatchTimer.Stop();
            completionBatchTimer.Tick -= FlushCompletionNotice;
            completionBatchTimer.Tick += FlushCompletionNotice;
            completionBatchTimer.Start();
        }

        private void FlushCompletionNotice(object? sender, EventArgs e)
        {
            if (exitRequested) { StopSyncNotifications(); return; }
            // Keep batching until uploads, downloads and sync sessions finish.
            if (HasActiveTransfers || activePeerSessions > 0 || peerSyncBusy) return;
            completionBatchTimer.Stop();
            completionBatchTimer.Tick -= FlushCompletionNotice;
            if (!completionPending) return;
            bool failed = completionFailed;
            int items = completionItems;
            int sent = completionSent, received = completionReceived;
            string error = completionError;
            completionPending = completionFailed = false;
            completionItems = 0; completionError = "";
            completionSent = completionReceived = 0;
            if (!IsVisible || WindowState == WindowState.Minimized) return;
            ShowCompletionNotice(failed, items, error);
            if (failed && items > 0) CompletionNoticeTitle.Text = T("Sync incomplete", "لم تكتمل المزامنة");
            if (items > 0)
                CompletionNoticeDetail.Text = T($"Sent {sent} · Received {received}", $"تم إرسال {sent} · تم استقبال {received}") +
                    (failed ? "\n" + (string.IsNullOrWhiteSpace(error) ? T("Some devices could not finish syncing", "تعذّر إكمال المزامنة مع بعض الأجهزة") : error) : "");
        }

        private void ShowCompletionNotice(bool failed, int items, string error) =>
            ShowCompletionNoticeCore(failed, items, error, null);

        private void ShowCompletionNoticeCore(bool failed, int items, string error, string? title)
        {
            if (exitRequested) return;
            completionHideTimer.Stop();
            ++completionNoticeAnimationVersion;
            completionNoticeOpen = true;
            bool visible = CompletionNotice.Visibility == Visibility.Visible;
            double opacity = visible ? CompletionNotice.Opacity : 0;
            double offset = visible ? CompletionNoticeOffset.Y : -18;
            double scale = visible ? CompletionNoticeScale.ScaleX : .98;
            CompletionNoticeTitle.Text = title ?? (failed ? T("Sync failed", "فشلت المزامنة") : T("Sync finished", "اكتملت المزامنة"));
            CompletionNoticeDetail.Text = title != null ? "" : failed
                ? (string.IsNullOrWhiteSpace(error) ? T("Please try again.", "يرجى إعادة المحاولة.") : error)
                : items > 0 ? T($"{items} item(s) updated", $"تم تحديث {items} عناصر")
                : T("Everything is up to date", "كل شيء محدّث");
            CompletionNoticeSymbol.Text = failed ? "!" : "✓";
            CompletionNoticeBadge.SetResourceReference(Border.BackgroundProperty, failed ? "ThemeDanger" : "ThemeSuccess");
            CompletionNotice.Visibility = Visibility.Visible;
            CompletionNotice.IsHitTestVisible = true;
            CompletionNotice.BeginAnimation(OpacityProperty, MakeEaseAnimation(opacity, 1, 220));
            CompletionNoticeOffset.BeginAnimation(TranslateTransform.YProperty, MakeEaseAnimation(offset, 0, 270));
            DoubleAnimation Settle() => MakeEaseAnimation(scale, 1, 270);
            CompletionNoticeScale.BeginAnimation(ScaleTransform.ScaleXProperty, Settle());
            CompletionNoticeScale.BeginAnimation(ScaleTransform.ScaleYProperty, Settle());
            completionHideTimer.Tick -= CompletionHideTimer_Tick;
            completionHideTimer.Tick += CompletionHideTimer_Tick;
            completionHideTimer.Start();
        }

        private void CompletionHideTimer_Tick(object? sender, EventArgs e) => HideCompletionNotice();
        private void DismissCompletionNotice_Click(object sender, RoutedEventArgs e) => HideCompletionNotice();

        private void HideCompletionNotice()
        {
            completionHideTimer.Stop();
            if (!completionNoticeOpen) return;
            completionNoticeOpen = false;
            int version = ++completionNoticeAnimationVersion;
            CompletionNotice.IsHitTestVisible = false;
            var fade = MakeEaseAnimation(CompletionNotice.Opacity, 0, 180);
            fade.Completed += (_, _) => FinishCompletionNoticeHide(version);
            CompletionNotice.BeginAnimation(OpacityProperty, fade);
            CompletionNoticeOffset.BeginAnimation(TranslateTransform.YProperty,
                MakeEaseAnimation(CompletionNoticeOffset.Y, -12, 180));
            CompletionNoticeScale.BeginAnimation(ScaleTransform.ScaleXProperty,
                MakeEaseAnimation(CompletionNoticeScale.ScaleX, .97, 180));
            CompletionNoticeScale.BeginAnimation(ScaleTransform.ScaleYProperty,
                MakeEaseAnimation(CompletionNoticeScale.ScaleY, .97, 180));
        }

        private void FinishCompletionNoticeHide(int version)
        {
            if (version == completionNoticeAnimationVersion && !completionNoticeOpen)
                CompletionNotice.Visibility = Visibility.Collapsed;
        }

        private void StopSyncNotifications()
        {
            completionBatchTimer.Stop(); completionHideTimer.Stop();
            completionBatchTimer.Tick -= FlushCompletionNotice;
            completionHideTimer.Tick -= CompletionHideTimer_Tick;
            completionPending = completionNoticeOpen = false;
            completionItems = completionSent = completionReceived = 0;
            completionFailed = false; completionError = "";
            ++completionNoticeAnimationVersion;
            CompletionNotice.Visibility = Visibility.Collapsed;
            CompletionNotice.IsHitTestVisible = false;
            CompletionNotice.BeginAnimation(OpacityProperty, null);
            CompletionNoticeOffset.BeginAnimation(TranslateTransform.YProperty, null);
            CompletionNoticeScale.BeginAnimation(ScaleTransform.ScaleXProperty, null);
            CompletionNoticeScale.BeginAnimation(ScaleTransform.ScaleYProperty, null);
        }
    }
}
