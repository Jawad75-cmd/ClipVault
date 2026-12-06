using System;
using System.Globalization;
using System.Windows.Threading;

namespace ClipVault
{
    public partial class MainWindow
    {
        private DispatcherTimer? historyDateTimer;

        private static string FormatHistoryDate(string value, bool arabic)
        {
            if (!DateTimeOffset.TryParse(value, CultureInfo.InvariantCulture,
                DateTimeStyles.AssumeUniversal, out var timestamp)) return "";
            var local = timestamp.LocalDateTime;
            var today = DateTime.Today;
            if (local.Date == today) return local.ToString("h:mm tt", CultureInfo.InvariantCulture);
            if (local.Date == today.AddDays(-1)) return arabic ? "أمس" : "Yesterday";
            return local.ToString("dd/MM/yy", CultureInfo.InvariantCulture);
        }

        // Presentation only: no database writes, history reload or synchronization.
        private void RefreshHistoryDateClock()
        {
            foreach (var entry in visibleEntries)
                entry.DisplayDate = FormatHistoryDate(entry.Timestamp, IsArabic);
            if (historyDateTimer == null)
            {
                historyDateTimer = new DispatcherTimer(DispatcherPriority.Background);
                historyDateTimer.Tick += (_, _) => RefreshHistoryDateClock();
            }
            historyDateTimer.Stop();
            var now = DateTime.Now;
            historyDateTimer.Interval = now.Date.AddDays(1) - now + TimeSpan.FromMilliseconds(100);
            historyDateTimer.Start();
        }
    }
}
