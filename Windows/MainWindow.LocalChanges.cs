using System;
using System.Threading;
using Microsoft.Data.Sqlite;
using System.Windows.Threading;

namespace ClipVault
{
    public partial class MainWindow
    {
        private readonly DispatcherTimer peerWriteDebounce = new() { Interval = TimeSpan.FromMilliseconds(600) };
        private bool peerTopologySyncPending;
        private int localChangeDispatchPending;

        private static void InitializeLocalSyncState(SqliteConnection connection)
        {
            using var command = connection.CreateCommand();
            command.CommandText = @"CREATE TABLE IF NOT EXISTS LocalSyncState (
                Id INTEGER PRIMARY KEY CHECK(Id=1), Revision INTEGER NOT NULL, Acknowledged INTEGER NOT NULL);
                INSERT OR IGNORE INTO LocalSyncState VALUES (1,
                    CASE WHEN EXISTS(SELECT 1 FROM ClipboardHistory) OR EXISTS(SELECT 1 FROM SyncTombstones) THEN 1 ELSE 0 END,0);";
            command.ExecuteNonQuery();
        }
        private void AttachLocalChangeTracking(SqliteConnection connection)
        {
            connection.CreateFunction("clipvault_local_change", () =>
            {
                if (!exitRequested && peerSync != null && !Dispatcher.HasShutdownStarted && Interlocked.Exchange(ref localChangeDispatchPending, 1) == 0)
                {
                    try { Dispatcher.BeginInvoke(new Action(() =>
                    {
                        Interlocked.Exchange(ref localChangeDispatchPending, 0);
                        ScheduleLocalPeerSync();
                    })); }
                    catch { Interlocked.Exchange(ref localChangeDispatchPending,0); }
                }
                return 0;
            });
            using var command = connection.CreateCommand();
            // TEMP triggers belong only to this local connection. Imports and
            // journal acknowledgements use an untracked connection. Revision
            // writes roll back with the history edit, so failed edits stay clean.
            const string changed = "UPDATE LocalSyncState SET Revision=Revision+1 WHERE Id=1; SELECT clipvault_local_change();";
            command.CommandText = $@"
                CREATE TEMP TRIGGER IF NOT EXISTS local_history_insert AFTER INSERT ON main.ClipboardHistory BEGIN {changed} END;
                CREATE TEMP TRIGGER IF NOT EXISTS local_history_delete AFTER DELETE ON main.ClipboardHistory BEGIN {changed} END;
                CREATE TEMP TRIGGER IF NOT EXISTS local_history_update AFTER UPDATE ON main.ClipboardHistory
                WHEN OLD.Content IS NOT NEW.Content OR OLD.ItemType IS NOT NEW.ItemType OR OLD.ImageFile IS NOT NEW.ImageFile
                  OR OLD.ContentHash IS NOT NEW.ContentHash OR OLD.IsPinned IS NOT NEW.IsPinned OR OLD.SortOrder IS NOT NEW.SortOrder
                  OR OLD.IsDeleted IS NOT NEW.IsDeleted OR OLD.DeletedAt IS NOT NEW.DeletedAt OR OLD.SyncId IS NOT NEW.SyncId
                BEGIN {changed} END;
                CREATE TEMP TRIGGER IF NOT EXISTS local_tombstone_insert AFTER INSERT ON main.SyncTombstones BEGIN {changed} END;
                CREATE TEMP TRIGGER IF NOT EXISTS local_tombstone_update AFTER UPDATE ON main.SyncTombstones
                WHEN OLD.UpdatedAt IS NOT NEW.UpdatedAt OR OLD.ItemType IS NOT NEW.ItemType BEGIN {changed} END;";
            command.ExecuteNonQuery();
        }
        private static void DetachLocalChangeTracking(SqliteConnection connection)
        {
            // Pooling can reuse a handle previously leased for local edits.
            using var command = connection.CreateCommand();
            command.CommandText = @"DROP TRIGGER IF EXISTS temp.local_history_insert;
                DROP TRIGGER IF EXISTS temp.local_history_delete; DROP TRIGGER IF EXISTS temp.local_history_update;
                DROP TRIGGER IF EXISTS temp.local_tombstone_insert; DROP TRIGGER IF EXISTS temp.local_tombstone_update;";
            command.ExecuteNonQuery();
        }
        private (long Revision, long Acknowledged) ReadLocalSyncState()
        {
            using var connection = Connect(trackLocalChanges: false);
            using var command = connection.CreateCommand();
            command.CommandText = "SELECT Revision,Acknowledged FROM LocalSyncState WHERE Id=1;";
            using var reader = command.ExecuteReader();
            return reader.Read() ? (reader.GetInt64(0), reader.GetInt64(1)) : (0, 0);
        }
        private void AcknowledgeLocalSync(long revision)
        {
            using var connection = Connect(trackLocalChanges: false);
            using var command = connection.CreateCommand();
            command.CommandText = "UPDATE LocalSyncState SET Acknowledged=MAX(Acknowledged,MIN(Revision,$revision)) WHERE Id=1;";
            command.Parameters.AddWithValue("$revision", revision); command.ExecuteNonQuery();
        }
        private bool HasPendingLocalSync()
        {
            var state=ReadLocalSyncState();
            return state.Revision>state.Acknowledged || peerTopologySyncPending;
        }
        private void RequestPeerTopologySync()
        {
            peerTopologySyncPending=true;
            // Trust/permission changes also need delivery after a restart.
            try
            {
                using var connection=Connect(trackLocalChanges:false);
                using var command=connection.CreateCommand();
                command.CommandText="UPDATE LocalSyncState SET Revision=Revision+1 WHERE Id=1;";
                command.ExecuteNonQuery();
            }
            catch(Exception ex) { ReportPeerStatus(ex.Message); }
            ScheduleLocalPeerSync();
        }
        private void ScheduleLocalPeerSync()
        {
            if (exitRequested || peerSync?.PeerCount is not > 0) return;
            peerWriteDebounce.Stop(); peerWriteDebounce.Start();
        }
        private async void DrainLocalPeerChanges(object? sender, EventArgs e)
        {
            peerWriteDebounce.Stop();
            if (peerSyncBusy || peerSync?.PeerCount is not > 0) return;
            try
            {
                if (!HasPendingLocalSync()) return;
                await SyncPairedDevicesAsync(false);
            }
            catch(Exception ex) { ReportPeerStatus("Local change sync deferred: "+ex.Message); }
        }
    }
}
