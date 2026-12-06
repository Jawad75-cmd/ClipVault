using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Threading;
using Microsoft.Data.Sqlite;

namespace ClipVault
{
    public partial class MainWindow
    {
        private object? peerContentGate;
        private object PeerContentGate => System.Threading.LazyInitializer.EnsureInitialized(ref peerContentGate)!;
        private DispatcherTimer? trashRetentionTimer;

        private void StartTrashRetention()
        {
            trashRetentionTimer = new DispatcherTimer { Interval = TimeSpan.FromHours(1) };
            trashRetentionTimer.Tick += (_, _) => ExpireTrash();
            trashRetentionTimer.Start();
            Dispatcher.BeginInvoke(new Action(ExpireTrash), DispatcherPriority.Background);
        }

        private async void ExpireTrash()
        {
            if (exitRequested) return;
            try
            {
                if (await Task.Run(() => PurgeHistory(DateTime.UtcNow.AddDays(-30), trashOnly: true, local: true)) && !exitRequested)
                {
                    LoadClipboardHistory();
                    RefreshDatabaseStatsIfOpen();
                }
            }
            catch (Exception error) { ReportPeerStatus(error.Message); }
        }

        private async void EraseStoredContentButton_Click(object sender, RoutedEventArgs e)
        {
            if (!await ShowAppDialogAsync(T("Erase all stored content?", "مسح كل المحتوى المحفوظ؟"),
                T("Permanently erase saved text, pictures, files, and Trash on this device and paired devices. Offline devices receive the deletion when they sync. Content saved or changed after the erase is kept.",
                  "سيُمسح النص والصور والملفات وسلة المحذوفات نهائيًا على هذا الجهاز والأجهزة المقترنة. يصل الحذف للأجهزة غير المتصلة عند المزامنة. يبقى المحتوى الذي يُحفظ أو يُعدّل بعد المسح."),
                T("Erase all content", "مسح كل المحتوى"), destructive: true)) return;
            try
            {
                DateTime cutoff = DateTime.UtcNow;
                string[] targets = peerSync?.GetPairedDevices().Select(device => device.Id).ToArray() ?? Array.Empty<string>();
                await Task.Run(() => PurgeHistory(cutoff, trashOnly: false, local: true, targets));
                peerSync?.PublishErase(cutoff, targets);
                RequestPeerTopologySync();
                LoadClipboardHistory();
                RefreshDatabaseStatsIfOpen();
            }
            catch (Exception error)
            {
                await ShowAppDialogAsync(T("Erase failed", "تعذر المسح"), error.Message, "OK", false);
            }
        }

        private static DateTime ReadEraseCutoff(SqliteConnection connection, SqliteTransaction? transaction = null)
        {
            using var command = connection.CreateCommand();
            command.Transaction = transaction;
            command.CommandText = "SELECT ErasedThrough FROM HistoryEraseState WHERE Id=1;";
            return DateTime.TryParse(command.ExecuteScalar() as string, CultureInfo.InvariantCulture,
                DateTimeStyles.RoundtripKind, out var cutoff) ? cutoff.ToUniversalTime() : DateTime.UnixEpoch;
        }

        private static Dictionary<string, DateTime> ReadEraseTargets(SqliteConnection connection)
        {
            using var command = connection.CreateCommand();
            command.CommandText = "SELECT DeviceId, ErasedThrough FROM HistoryEraseTargets;";
            using var reader = command.ExecuteReader();
            var targets = new Dictionary<string, DateTime>(StringComparer.Ordinal);
            while (reader.Read())
                if (DateTime.TryParse(reader.GetString(1), CultureInfo.InvariantCulture, DateTimeStyles.RoundtripKind, out var cutoff))
                    targets[reader.GetString(0)] = cutoff;
            return targets;
        }

        private bool PurgeHistory(DateTime cutoff, bool trashOnly, bool local, string[]? targets = null)
        {
            lock (PeerContentGate)
            {
                using var connection = Connect(trackLocalChanges: local);
                using var transaction = connection.BeginTransaction();
                if (!trashOnly && ReadEraseCutoff(connection, transaction) >= cutoff) return false;

                string predicate = trashOnly
                    ? "IsDeleted=1 AND julianday(DeletedAt) <= julianday($cutoff)"
                    : "julianday(UpdatedAt) <= julianday($cutoff) OR julianday(UpdatedAt) IS NULL";
                using var command = connection.CreateCommand();
                command.Transaction = transaction;
                command.Parameters.AddWithValue("$cutoff", cutoff.ToString("O"));
                command.Parameters.AddWithValue("$now", DateTime.UtcNow.ToString("O"));
                command.CommandText = $@"INSERT OR IGNORE INTO HistoryMediaCleanup(Kind, Name)
                    SELECT ItemType, ImageFile FROM ClipboardHistory
                    WHERE ({predicate}) AND ItemType IN ('Image','File','Folder') AND ImageFile IS NOT NULL AND ImageFile <> '';";
                command.ExecuteNonQuery();

                command.CommandText = $@"INSERT INTO SyncTombstones(SyncId, UpdatedAt, ItemType)
                    SELECT SyncId, $now, ItemType FROM ClipboardHistory WHERE {predicate}
                    ON CONFLICT(SyncId) DO UPDATE SET UpdatedAt=excluded.UpdatedAt, ItemType=excluded.ItemType
                    WHERE excluded.UpdatedAt > SyncTombstones.UpdatedAt;";
                command.ExecuteNonQuery();
                command.CommandText = $"DELETE FROM ClipboardHistory WHERE {predicate};";
                int removed = command.ExecuteNonQuery();
                if (!trashOnly)
                {
                    command.CommandText = "UPDATE HistoryEraseState SET ErasedThrough=$cutoff WHERE Id=1;";
                    command.ExecuteNonQuery();
                    if (targets is { Length: > 0 })
                    {
                        command.CommandText = "INSERT INTO HistoryEraseTargets(DeviceId, ErasedThrough) VALUES ($device, $cutoff) " +
                            "ON CONFLICT(DeviceId) DO UPDATE SET ErasedThrough=excluded.ErasedThrough;";
                        var device = command.Parameters.AddWithValue("$device", "");
                        foreach (string target in targets)
                        {
                            device.Value = target;
                            command.ExecuteNonQuery();
                        }
                    }
                }
                transaction.Commit();
                RetryHistoryMediaCleanup(connection);
                return removed > 0 || !trashOnly;
            }
        }

        private void RetryHistoryMediaCleanup(SqliteConnection connection)
        {
            using var command = connection.CreateCommand();
            command.CommandText = @"SELECT Kind, Name FROM HistoryMediaCleanup AS pending
                WHERE NOT EXISTS (SELECT 1 FROM ClipboardHistory WHERE ImageFile=pending.Name AND ItemType=pending.Kind);";
            var pending = new List<(string Kind, string Name)>();
            using (var reader = command.ExecuteReader())
                while (reader.Read()) pending.Add((reader.GetString(0), reader.GetString(1)));

            command.CommandText = "DELETE FROM HistoryMediaCleanup WHERE Kind=$kind AND Name=$name;";
            var kind = command.Parameters.AddWithValue("$kind", "");
            var name = command.Parameters.AddWithValue("$name", "");
            foreach (var payload in pending)
            {
                if (Path.GetFileName(payload.Name) != payload.Name || payload.Name.TrimEnd(' ', '.') != payload.Name)
                    continue;
                try
                {
                    if (payload.Kind == "Image")
                    {
                        File.Delete(ImagePathFor(payload.Name));
                        if (thumbnailCacheLock != null)
                            lock (thumbnailCacheLock) thumbnailCache.Remove(payload.Name);
                    }
                    else
                    {
                        string path = FileStorePath(payload.Name);
                        if (File.Exists(path)) File.Delete(path);
                        else Directory.Delete(path, recursive: true);
                    }
                }
                catch (DirectoryNotFoundException) { }
                catch (IOException) { continue; }
                catch (UnauthorizedAccessException) { continue; }

                kind.Value = payload.Kind;
                name.Value = payload.Name;
                command.ExecuteNonQuery();
            }
        }
    }
}
