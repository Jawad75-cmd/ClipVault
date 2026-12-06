using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using Microsoft.Data.Sqlite;

namespace ClipVault
{
    public partial class MainWindow
    {
        private const int HistoryPageSize = 64;
        private const int HistoryPreviewCharacters = 768;
        private string historyQuery = "";
        private int historyRequestedLimit = HistoryPageSize;
        private int historyOffset;
        private bool historyHasMore;
        private bool historyPageLoading;

        private HistorySnapshot? ReadHistoryPage(HistoryTab tab, string query, int offset, int limit, CancellationToken token)
        {
            if (token.IsCancellationRequested) return null;
            using var connection = Connect(false);
            return ReadHistoryPageCore(connection, tab, query, offset, limit, token);
        }

        private static HistorySnapshot? ReadHistoryPageCore(SqliteConnection connection, HistoryTab tab, string query,
            int offset, int limit, CancellationToken token)
        {
            if (token.IsCancellationRequested) return null;
            // SQLite's built-in NOCASE/LOWER only folds ASCII. Retain the existing
            // ordinal ignore-case semantics (including non-ASCII) over full stored text.
            connection.CreateFunction<string, string, bool>("history_contains", (value, needle) =>
                value?.Contains(needle, StringComparison.OrdinalIgnoreCase) == true, isDeterministic: true);
            string predicate = tab switch
            {
                HistoryTab.Text => "IsDeleted=0 AND ItemType='Text'",
                HistoryTab.Pictures => "IsDeleted=0 AND ItemType='Image'",
                HistoryTab.Files => "IsDeleted=0 AND ItemType IN ('File','Folder')",
                _ => "IsDeleted=1"
            };
            string order = tab == HistoryTab.Trash ? "DeletedAt DESC,Id DESC" : "IsPinned DESC,SortOrder ASC,Id DESC";
            using var command = connection.CreateCommand();
            command.CommandText = $@"SELECT Id,
                CASE WHEN ItemType='Text' THEN substr(Content,1,$preview) ELSE Content END,
                IsPinned,ItemType,ImageFile,COALESCE(DeletedAt,CreatedAt),
                ItemType='Text' AND length(Content)>$preview
                FROM ClipboardHistory WHERE {predicate}
                AND ($query='' OR history_contains(Content,$query) OR
                    (ItemType='Image' AND history_contains('picture screenshot image',$query)))
                ORDER BY {order} LIMIT $limit OFFSET $offset;";
            command.Parameters.AddWithValue("$preview", HistoryPreviewCharacters);
            command.Parameters.AddWithValue("$query", query);
            command.Parameters.AddWithValue("$limit", Math.Clamp(limit, 1, HistoryPageSize));
            command.Parameters.AddWithValue("$offset", Math.Max(0, offset));
            var rows = new List<HistoryRow>(HistoryPageSize);
            using var reader = command.ExecuteReader();
            while (!token.IsCancellationRequested && reader.Read())
                rows.Add(new HistoryRow(reader.GetInt64(0), reader.GetString(1), reader.GetInt64(2) != 0,
                    reader.GetString(3), reader.IsDBNull(4) ? "" : reader.GetString(4),
                    reader.IsDBNull(5) ? "" : reader.GetString(5), reader.GetInt64(6) != 0));
            return token.IsCancellationRequested ? null : new HistorySnapshot(rows);
        }

        private HistorySnapshot? ReadHistoryRange(HistoryTab tab, string query, int limit, CancellationToken token)
        {
            if (token.IsCancellationRequested) return null;
            using var connection = Connect(false);
            // A refresh of an already scrolled list uses one read snapshot so incoming
            // inserts cannot shift offsets between page reads. All SQL readers stay bounded.
            using var transaction = connection.BeginTransaction(deferred: true);
            var rows = new List<HistoryRow>();
            while (rows.Count < limit)
            {
                var page = ReadHistoryPageCore(connection, tab, query, rows.Count, Math.Min(HistoryPageSize, limit - rows.Count), token);
                if (page == null) return null;
                rows.AddRange(page.Rows);
                if (page.Rows.Count < Math.Min(HistoryPageSize, limit - (rows.Count - page.Rows.Count))) break;
            }
            return token.IsCancellationRequested ? null : new HistorySnapshot(rows);
        }

        private string? ReadHistoryContent(long id)
        {
            using var connection = Connect(false);
            using var command = connection.CreateCommand();
            command.CommandText = "SELECT Content FROM ClipboardHistory WHERE Id=$id;";
            command.Parameters.AddWithValue("$id", id);
            return command.ExecuteScalar() as string;
        }

        private async Task LoadNextHistoryPageAsync()
        {
            if (!historyDatabaseReady || exitRequested || !historyHasMore || historyPageLoading ||
                historyLoadCancellation != null || dragLayoutActive || tabTransitionPending) return;
            historyPageLoading = true;
            int version = historyLoadVersion, offset = historyOffset;
            var tab = currentTab; string query = historyQuery;
            try
            {
                var page = await Task.Run(() => ReadHistoryPage(tab, query, offset, HistoryPageSize, CancellationToken.None));
                if (page == null || version != historyLoadVersion || tab != currentTab || exitRequested) return;
                if (dragLayoutActive) { historyRefreshAfterDrag = true; return; }
                var viewer = FindScrollViewer(HistoryList);
                double offsetBeforeAppend = viewer?.VerticalOffset ?? 0;
                var ids = visibleEntries.Select(x => x.Id).ToHashSet();
                foreach (var entry in CreateHistoryEntries(page, IsArabic, new HashSet<long>()))
                    if (ids.Add(entry.Id)) visibleEntries.Add(entry);
                // A VirtualizingStackPanel at its trailing edge may follow new
                // items. Hold the current viewport while its extent grows.
                HistoryList.UpdateLayout();
                viewer?.ScrollToVerticalOffset(offsetBeforeAppend);
                HistoryList.UpdateLayout();
                historyOffset += page.Rows.Count;
                historyHasMore = page.Rows.Count == HistoryPageSize;
                // From the first page onward keep pixel-based recycling enabled;
                // appending does not replace ItemsSource or stop the active scroll clock.
                UpdateEmptyState();
            }
            catch (Exception error) { Debug.WriteLine("History page load failed: " + error); }
            finally { historyPageLoading = false; }
        }

        private static bool SameHistoryEntry(ClipboardEntry a, ClipboardEntry b) =>
            a.Id == b.Id && a.Content == b.Content && a.ContentClipped == b.ContentClipped &&
            a.DisplayDate == b.DisplayDate && a.Timestamp == b.Timestamp && a.ContentAlignment == b.ContentAlignment && a.KindLabel == b.KindLabel && a.ImageFile == b.ImageFile &&
            a.IsPinned == b.IsPinned && a.IsPicture == b.IsPicture && a.IsFile == b.IsFile && a.IsFolder == b.IsFolder;

        private void ReconcileHistoryEntries(List<ClipboardEntry> entries)
        {
            var wanted = entries.Select(x => x.Id).ToHashSet();
            for (int i = visibleEntries.Count - 1; i >= 0; i--)
                if (!wanted.Contains(visibleEntries[i].Id)) visibleEntries.RemoveAt(i);
            for (int i = 0; i < entries.Count; i++)
            {
                if (i < visibleEntries.Count && ReferenceEquals(visibleEntries[i], entries[i])) continue;
                int old = visibleEntries.IndexOf(entries[i]);
                if (old >= 0) visibleEntries.Move(old, i);
                else if (i < visibleEntries.Count && visibleEntries[i].Id == entries[i].Id) visibleEntries[i] = entries[i];
                else visibleEntries.Insert(i, entries[i]);
            }
            while (visibleEntries.Count > entries.Count) visibleEntries.RemoveAt(visibleEntries.Count - 1);
        }
    }
}
