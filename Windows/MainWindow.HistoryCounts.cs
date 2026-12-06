using System;
using System.Diagnostics;
using System.Threading.Tasks;

namespace ClipVault
{
    public partial class MainWindow
    {
        private int tabCountsVersion;
        private sealed record HistoryCounts(long TextCount, long PictureCount, long FileCount, long TrashCount);

        // Refresh badges independently so a copy into another tab never resets
        // the current list, selection, or smooth scrolling.
        private async Task RefreshTabCountsAsync()
        {
            if (!historyDatabaseReady || exitRequested) return;
            int version = ++tabCountsVersion;
            try
            {
                HistoryCounts counts = await Task.Run(ReadHistoryCounts);
                if (exitRequested || version != tabCountsVersion) return;
                ApplyTabCounts(counts);
            }
            catch (Exception ex) { Debug.WriteLine("History counts refresh failed: " + ex); }
        }

        private HistoryCounts ReadHistoryCounts()
        {
            using var connection = Connect();
            long textCount = 0, pictureCount = 0, fileCount = 0, trashCount = 0;
            using (var counts = connection.CreateCommand())
            {
                counts.CommandText = @"
                    SELECT
                        COALESCE(SUM(CASE WHEN IsDeleted = 0 AND ItemType = 'Text' THEN 1 ELSE 0 END),0),
                        COALESCE(SUM(CASE WHEN IsDeleted = 0 AND ItemType = 'Image' THEN 1 ELSE 0 END),0),
                        COALESCE(SUM(CASE WHEN IsDeleted = 1 THEN 1 ELSE 0 END),0),
                        COALESCE(SUM(CASE WHEN IsDeleted = 0 AND ItemType IN ('File','Folder') THEN 1 ELSE 0 END),0)
                    FROM ClipboardHistory;";
                using var result = counts.ExecuteReader();
                if (result.Read())
                {
                    textCount = result.GetInt64(0);
                    pictureCount = result.GetInt64(1);
                    trashCount = result.GetInt64(2);
                    fileCount = result.GetInt64(3);
                }
            }
            return new HistoryCounts(textCount, pictureCount, fileCount, trashCount);
        }

        private void ApplyTabCounts(HistoryCounts counts)
        {
            TextTabCount.Text = counts.TextCount.ToString("N0");
            PicturesTabCount.Text = counts.PictureCount.ToString("N0");
            FilesTabCount.Text = counts.FileCount.ToString("N0");
            TrashTabCount.Text = counts.TrashCount.ToString("N0");
            DeleteAllButton.IsEnabled = currentTab switch
            {
                HistoryTab.Text => counts.TextCount > 0,
                HistoryTab.Pictures => counts.PictureCount > 0,
                HistoryTab.Files => counts.FileCount > 0,
                _ => false
            };
            EmptyTrashButton.IsEnabled = counts.TrashCount > 0;
            RestoreAllButton.IsEnabled = counts.TrashCount > 0;
        }
    }
}
