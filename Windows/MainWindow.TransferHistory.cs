using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text.Json;
using System.Threading.Tasks;
using System.Windows;

namespace ClipVault
{
    public partial class MainWindow
    {
        private bool transferHistoryLoaded, transferHistoryOpen;
        private readonly HashSet<Guid> clearedTransferHistory = new();
        private bool clearingTransferHistory;
        private bool IsTransferHistory(TransferVisual row) => IsTerminalTransfer(row) && !clearedTransferHistory.Contains(row.Id);
        private Task transferHistoryWrite = Task.CompletedTask;
        private sealed record TransferHistoryRecord(Guid Id, string Direction, string Kind, string Name, string Peer, long Total, DateTime CompletedAt,
            string? Stage = null, long? Bytes = null, DateTime? TerminalAt = null);
        private void EnsureTransferHistory()
        {
            if (transferHistoryLoaded) return;
            transferHistoryLoaded = true;
            try
            {
                var path = Path.Combine(dataFolder, "transfer-history.json");
                if (!File.Exists(path)) return;
                foreach (var saved in JsonSerializer.Deserialize<List<TransferHistoryRecord>>(File.ReadAllText(path)) ?? new())
                {
                    if (transferVisuals.ContainsKey(saved.Id)) continue;
                    string stage = saved.Stage is "completed" or "cancelled" or "failed" ? saved.Stage : "completed";
                    long total = Math.Max(0L, saved.Total);
                    var row = new TransferVisual { Id = saved.Id, Batch = -1, Direction = saved.Direction, Kind = saved.Kind,
                        Name = saved.Name, PeerName = saved.Peer, Total = total, Bytes = Math.Clamp(saved.Bytes ?? (stage == "completed" ? total : 0L), 0L, total),
                        Stage = stage, LastUpdate = saved.TerminalAt ?? saved.CompletedAt };
                    transferVisuals.Add(row.Id, row); BuildTransferRow(row); UpdateTransferRow(row);
                }
            }
            catch (Exception ex) { System.Diagnostics.Debug.WriteLine("Transfer history load: " + ex); }
        }
        private void SaveTransferHistory()
        {
            var snapshot = transferVisuals.Values.Where(IsTransferHistory).Select(x =>
                new TransferHistoryRecord(x.Id, x.Direction, x.Kind, x.Name, x.PeerName, x.Total, x.LastUpdate, x.Stage, x.Bytes, x.LastUpdate)).ToArray();
            var path = Path.Combine(dataFolder, "transfer-history.json");
            transferHistoryWrite = transferHistoryWrite.ContinueWith(_ =>
            {
                try
                {
                    Directory.CreateDirectory(dataFolder);
                    File.WriteAllText(path + ".tmp", JsonSerializer.Serialize(snapshot));
                    File.Move(path + ".tmp", path, true);
                }
                catch (Exception ex) { System.Diagnostics.Debug.WriteLine("Transfer history save: " + ex); }
            }, TaskScheduler.Default);
        }
        private async void ClearTransferHistoryButton_Click(object sender, RoutedEventArgs e)
        {
            if (clearingTransferHistory) return;
            clearingTransferHistory = true;
            try
            {
                if (!await ShowAppDialogAsync(T("Clear transfer history?", "مسح سجل التحويلات؟"),
                    T("This will remove saved transfer records. Your transferred files will not be deleted, and active transfers will continue.",
                      "ستُحذف سجلات النقل المحفوظة فقط. لن تُحذف ملفاتك المنقولة، وستستمر العمليات الجارية."),
                    T("Clear History", "مسح السجل"), destructive: true)) return;
                var toClear=transferVisuals.Values.Where(IsTransferHistory).ToArray();
                if(SystemParameters.ClientAreaAnimation && toClear.Length>0) {
                    foreach(var row in toClear) row.Container?.BeginAnimation(OpacityProperty,MakeEaseAnimation(1,0,160));
                    await Task.Delay(160);
                }
                foreach (var row in toClear)
                {
                    clearedTransferHistory.Add(row.Id);
                    if (row.Container != null) {
                        (row.Container.Parent as System.Windows.Controls.Panel)?.Children.Remove(row.Container);
                    }
                    row.Container = null; row.Bar = null; row.Summary = null; row.Percentage = null;
                    row.StateBadge = null; row.StateLabel = null; row.SpeedLabel = null; row.StopButton = null; row.ProgressContainer = null; row.DetailsLabel = null; row.TimeLabel = null; row.OutcomeIcon = null; row.OutcomeGlyph = null;
                }
                SaveTransferHistory(); UpdateTransferDirection();
                TransferRows.BeginAnimation(OpacityProperty, MakeEaseAnimation(.4, 1, 180));
            }
            finally { clearingTransferHistory = false; }
        }

        private void TransferHistoryButton_Click(object sender, RoutedEventArgs e)
        {
            EnsureTransferHistory();
            StopTransferScrollMotion();
            transferHistoryOpen = !transferHistoryOpen;
            transferDirection="all"; transferHistoryStatus="all";
            UpdateTransferDirection();
            TransferPopup.BeginAnimation(OpacityProperty, MakeEaseAnimation(.65, 1, 200));
            TransferPopupOffset.BeginAnimation(System.Windows.Media.TranslateTransform.YProperty, MakeEaseAnimation(5, 0, 200));
            TransferRows.BeginAnimation(OpacityProperty, MakeEaseAnimation(.5, 1, 200));
            if (TransferRows.RenderTransform is System.Windows.Media.TranslateTransform slide)
                slide.BeginAnimation(System.Windows.Media.TranslateTransform.XProperty, MakeEaseAnimation(8, 0, 200));
            TransferHistoryButton.BeginAnimation(OpacityProperty, MakeEaseAnimation(.6, 1, 180));
        }
    }
}
