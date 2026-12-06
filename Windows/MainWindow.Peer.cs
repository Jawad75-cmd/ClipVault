using System;
using System.Collections.Generic;
using System.IO;
using System.IO.Compression;
using System.Linq;
using System.Text;
using System.Security.Cryptography;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using Microsoft.Data.Sqlite;
using QRCoder;

namespace ClipVault
{
    public partial class MainWindow
    {
        private PeerSyncService? peerSync;
        private bool peerSyncBusy;
        private readonly DispatcherTimer peerUiRefreshTimer = new() { Interval = TimeSpan.FromMilliseconds(450) };
        private string currentPairingLink = "";
        private int pairingDisplayInitialPeerCount;
        private int pendingPairingReports;
        private void InitializePeerSync()
        {
            try
            {
                peerSync = new PeerSyncService(Path.Combine(dataFolder, "paired-devices.dat"),
                    async () =>
                    {
                        bool mediaOnly = await Dispatcher.InvokeAsync(() => !preferences.P2PTextSharingConsent);
                        return await Task.Run(() => GetLocalPeerItems(mediaOnly));
                    },
                    async (item, staging) =>
                    {
                        // Disk/database updates are done off the UI thread.
                        bool allowed = await Dispatcher.InvokeAsync(() => CanSyncKind(item.Kind));
                        if (!allowed) return false;
                        bool acceptText = preferences.P2PTextSharingConsent;
                        bool changed = await Task.Run(() => ApplyPeerItem(item, staging, acceptText));
                        if (changed)
                            await Dispatcher.InvokeAsync(() =>
                            {
                                // Coalesce large batches into one UI refresh.
                                peerUiRefreshTimer.Stop();
                                peerUiRefreshTimer.Start();
                            });
                        return changed;
                    }, () => preferences.P2PTextSharingConsent) { CanSyncKind = CanSyncKind };
                using (var connection = Connect(trackLocalChanges: false))
                {
                    peerSync.PublishErase(ReadEraseCutoff(connection));
                    foreach (var target in ReadEraseTargets(connection))
                        peerSync.PublishErase(target.Value, new[] { target.Key });
                }
                ApplySyncedContentSettings(peerSync.SavedContentSettings);
                peerSync.ApplyRemoteControls = async (settings, erase) =>
                {
                    if (settings.Count > 0)
                        await Dispatcher.InvokeAsync(() => ApplySyncedContentSettings(peerSync.SavedContentSettings));
                    bool erased = erase != DateTime.UnixEpoch &&
                        await Task.Run(() => PurgeHistory(erase, trashOnly: false, local: false));
                    await Dispatcher.InvokeAsync(() =>
                    {
                        if (erased)
                        {
                            LoadClipboardHistory();
                            RefreshDatabaseStatsIfOpen();
                        }
                    });
                };
                peerSync.PairingSucceeded += () => Dispatcher.BeginInvoke(new Action(() =>
                {
                    pendingPairingReports++;
                    ClosePairingQr();
                    RefreshPeerSyncStatus();
                    ShowCompletionNoticeCore(false, 0, "", T("Device paired successfully", "تم ربط الجهاز بنجاح"));
                }));
                peerUiRefreshTimer.Tick += (_, _) =>
                {
                    peerUiRefreshTimer.Stop();
                    LoadClipboardHistory();
                    RefreshDatabaseStatsIfOpen();
                };
                peerSync.StatusChanged += message => Dispatcher.BeginInvoke(new Action(() =>
                {
                    ReportPeerStatus(message);
                    RefreshPeerSyncStatus();
                }));
                peerSync.MeshChanged += () => Dispatcher.BeginInvoke(new Action(() =>
                {
                    RefreshPeerSyncStatus();
                    UpdateSyncKinds();
                    RequestPeerTopologySync();
                }));
                peerSync.SessionActivityChanged += started => Dispatcher.BeginInvoke(new Action(() =>
                    TrackPeerSession(started)));
                peerSync.TransferChanged += report => Dispatcher.BeginInvoke(new Action(() =>
                    ShowPeerTransfer(report)));
                peerSync.SyncFinished += report => Dispatcher.BeginInvoke(new Action(() =>
                {
                    if (report.Succeeded && pendingPairingReports > 0)
                    {
                        pendingPairingReports--;
                        return;
                    }
                    QueueSyncNotice("P2P", report.Succeeded, report.Sent, report.Received,
                        report.Succeeded ? "" : report.Remote + ": " + (report.Error ?? T("No response", "لا توجد استجابة")), manual: report.Manual);
                    if (report.Succeeded && PairingResultPanel.Visibility == Visibility.Visible &&
                        peerSync?.PeerCount > pairingDisplayInitialPeerCount)
                    {
                        ClosePairingQr();
                        RefreshPeerSyncStatus();
                    }
                }));
                if (peerSync.HostingEnabled) peerSync.StartListening();
                peerWriteDebounce.Tick += DrainLocalPeerChanges;
                System.Net.NetworkInformation.NetworkChange.NetworkAvailabilityChanged += PeerNetworkAvailabilityChanged;
                if (peerSync.PeerCount > 0)
                    Dispatcher.BeginInvoke(new Action(async () => await SyncPairedDevicesAsync(false)), DispatcherPriority.Background);
                ReportPeerStatus(peerSync.PeerCount > 0
                    ? $"{peerSync.PeerCount} paired connection(s). LAN sync runs automatically."
                    : "No paired devices. ClipVault works locally without an account.");
                RefreshPeerSyncStatus();
                UpdateSyncKinds();
            }
            catch (Exception ex)
            {
                ReportPeerStatus("Direct sync unavailable: " + ex.Message);
            }
        }

        private void PeerNetworkAvailabilityChanged(object? sender, System.Net.NetworkInformation.NetworkAvailabilityEventArgs e)
        {
            if (!e.IsAvailable || Dispatcher.HasShutdownStarted) return;
            Dispatcher.BeginInvoke(new Action(async () =>
            {
                if (!exitRequested) await SyncPairedDevicesAsync(false);
            }), DispatcherPriority.Background);
        }

        private List<PeerSyncService.PeerItem> GetLocalPeerItems(bool mediaOnly)
        {
            // Text sharing requires explicit permission, including text saved by earlier versions.
            var output = new List<PeerSyncService.PeerItem>();
            using var connection = Connect();
            using (var command = connection.CreateCommand())
            {
                command.CommandText = @"SELECT SyncId,ItemType,Content,IsPinned,IsDeleted,
                    SortOrder,UpdatedAt,ContentHash,ImageFile,UnpinnedSortOrder FROM ClipboardHistory
                    WHERE ($mediaOnly=0 OR ItemType<>'Text');";
                command.Parameters.AddWithValue("$mediaOnly", mediaOnly ? 1 : 0);
                using var reader = command.ExecuteReader();
                while (reader.Read())
                {
                    if (!Guid.TryParse(reader.GetString(0), out Guid id)) continue;
                    string kind = reader.GetString(1);
                    string name = reader.IsDBNull(8) ? "" : reader.GetString(8);
                    string content = reader.GetString(2);
                    string? path = null;
                    if (name.Length > 0 && kind == "Image") path = ImagePathFor(name);
                    else if (name.Length > 0 && kind is "File" or "Folder")
                        path = Path.Combine(FileStorePath(name), SafeItemName(content));
                    output.Add(new PeerSyncService.PeerItem
                    {
                        Id = id, Kind = kind, Content = content,
                        Pinned = reader.GetInt64(3) != 0, Deleted = reader.GetInt64(4) != 0,
                        SortOrder = reader.IsDBNull(5) ? 0 : reader.GetInt64(5),
                        UnpinnedSortOrder = reader.IsDBNull(9) ? null : reader.GetInt64(9),
                        UpdatedAt = DateTime.Parse(reader.GetString(6)).ToUniversalTime(),
                        ContentHash = kind == "Text"
                            ? Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(content)))
                            : reader.IsDBNull(7) ? null : reader.GetString(7),
                        LocalPath = path, IsDirectory = kind == "Folder"
                    });
                }
            }
            using (var cmd = connection.CreateCommand())
            {
                cmd.CommandText = @"SELECT SyncId,UpdatedAt,ItemType FROM SyncTombstones
                    WHERE ($mediaOnly=0 OR ItemType<>'Text');";
                cmd.Parameters.AddWithValue("$mediaOnly", mediaOnly ? 1 : 0);
                using var reader = cmd.ExecuteReader();
                while (reader.Read())
                {
                    if (!Guid.TryParse(reader.GetString(0), out var id)) continue;
                    output.Add(new PeerSyncService.PeerItem
                    {
                        Id = id, Kind = reader.IsDBNull(2) ? "Text" : reader.GetString(2),
                        Purged = true, Deleted = true,
                        UpdatedAt = DateTime.Parse(reader.GetString(1)).ToUniversalTime()
                    });
                }
            }
            return output.GroupBy(x => x.Id).Select(g => g.OrderByDescending(x => x.UpdatedAt).First()).ToList();
        }

        private bool ApplyPeerItem(PeerSyncService.PeerItem item, string? stagedFile, bool allowText)
        {
            // Keep incoming imports and the erase transaction in a single order.
            lock (PeerContentGate)
                return ApplyPeerItemCore(item, stagedFile, allowText);
        }

        private bool ApplyPeerItemCore(PeerSyncService.PeerItem item, string? stagedFile, bool allowText)
        {
            if (item.Id == Guid.Empty || (item.Kind == "Text" && !allowText) ||
                item.Kind is not ("Text" or "Image" or "File" or "Folder")) return false;
            if (item.Content.Length > 1024 * 1024) return false;
            // Reject malformed text payloads. Do not trust metadata supplied by peers.
            if (item.Kind == "Text" && !item.Purged &&
                !string.IsNullOrEmpty(item.ContentHash) &&
                !string.Equals(item.ContentHash,
                    Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(item.Content))),
                    StringComparison.OrdinalIgnoreCase)) return false;
            using var connection = Connect(trackLocalChanges: false);
            if (!item.Purged && ReadEraseCutoff(connection) >= item.UpdatedAt) return false;
            string id = item.Id.ToString("D");
            using (var checkTombstone = connection.CreateCommand())
            {
                checkTombstone.CommandText = "SELECT UpdatedAt FROM SyncTombstones WHERE SyncId=$id;";
                checkTombstone.Parameters.AddWithValue("$id", id);
                if (checkTombstone.ExecuteScalar() is string when &&
                    DateTime.Parse(when).ToUniversalTime() >= item.UpdatedAt) return false;
            }
            string existingFile = "";
            using (var existing = connection.CreateCommand())
            {
                existing.CommandText = "SELECT UpdatedAt,ImageFile,ItemType,Content,ContentHash,IsPinned,IsDeleted,SortOrder FROM ClipboardHistory WHERE SyncId=$id;";
                existing.Parameters.AddWithValue("$id", id);
                using var r = existing.ExecuteReader();
                if (r.Read())
                {
                    existingFile = r.IsDBNull(1) ? "" : r.GetString(1);
                    // A matching database record does NOT mean the actual file arrived.
                    // Permit re-transfer at the same version if the payload is missing.
                    bool isMedia = item.Kind is "Image" or "File" or "Folder";
                    string localPath = !isMedia || item.Purged || item.Deleted ? ""
                        : item.Kind == "Image" ? ImagePathFor(existingFile)
                        : Path.Combine(FileStorePath(existingFile), SafeItemName(item.Content));
                    bool payloadMissing = isMedia && !item.Deleted && !item.Purged &&
                        (existingFile.Length == 0 ||
                         (item.Kind == "Folder" ? !Directory.Exists(localPath) : !File.Exists(localPath)));
                    // A revision-only update still advances the conflict clock, but is
                    // not a newly exchanged item for the user-facing sync result.
                    item.NoSemanticChange = !item.Purged && !payloadMissing &&
                        r.GetString(2) == item.Kind && r.GetString(3) == item.Content &&
                        string.Equals(r.IsDBNull(4) ? null : r.GetString(4), item.ContentHash, StringComparison.OrdinalIgnoreCase) &&
                        (r.GetInt64(5) != 0) == item.Pinned && (r.GetInt64(6) != 0) == item.Deleted &&
                        !r.IsDBNull(7) && r.GetInt64(7) == item.SortOrder;
                    if (isMedia && !item.Purged && !item.Deleted && stagedFile == null &&
                        (payloadMissing || r.GetString(2) != item.Kind || r.GetString(3) != item.Content ||
                         !string.Equals(r.IsDBNull(4) ? null : r.GetString(4), item.ContentHash, StringComparison.OrdinalIgnoreCase))) return false;
                    DateTime existingVersion = DateTime.Parse(r.GetString(0)).ToUniversalTime();
                    if (existingVersion >= item.UpdatedAt &&
                        !(existingVersion == item.UpdatedAt && payloadMissing && stagedFile != null)) return false;
                }
            }
            if (item.Purged)
            {
                using var transaction = connection.BeginTransaction();
                if (!CanCommitPeerVersion(connection, transaction, item, allowPayloadRepair: false)) return false;
                using (var tomb = connection.CreateCommand())
                {
                    tomb.Transaction = transaction;
                    tomb.CommandText = @"INSERT INTO SyncTombstones (SyncId,UpdatedAt,ItemType)
                        VALUES ($id,$when,$kind) ON CONFLICT(SyncId) DO UPDATE SET
                        UpdatedAt=excluded.UpdatedAt,ItemType=excluded.ItemType
                        WHERE excluded.UpdatedAt > SyncTombstones.UpdatedAt;";
                    tomb.Parameters.AddWithValue("$id", id);
                    tomb.Parameters.AddWithValue("$when", item.UpdatedAt.ToString("O"));
                    tomb.Parameters.AddWithValue("$kind", item.Kind);
                    tomb.ExecuteNonQuery();
                }
                using (var delete = connection.CreateCommand())
                {
                    delete.Transaction = transaction;
                    delete.CommandText = "DELETE FROM ClipboardHistory WHERE SyncId=$id;";
                    delete.Parameters.AddWithValue("$id", id);
                    delete.ExecuteNonQuery();
                }
                transaction.Commit();
                if (existingFile.Length > 0)
                {
                    if (item.Kind == "Image") try { File.Delete(ImagePathFor(existingFile)); } catch { }
                    else if (item.Kind is "File" or "Folder") RemoveFileStorePath(FileStorePath(existingFile));
                }
                return true;
            }
            string storedName = existingFile;
            if (item.Kind == "Text")
            {
                // Match capture's space-insensitive comparison, including Trash.
                connection.CreateFunction<string, string>("clipvault_text_key", TextDuplicateKey.Normalize, isDeterministic: true);
                using var dup = connection.CreateCommand();
                dup.CommandText = "SELECT 1 FROM ClipboardHistory WHERE ItemType='Text' AND clipvault_text_key(Content)=$text COLLATE BINARY AND NOT EXISTS (SELECT 1 FROM ClipboardHistory WHERE SyncId=$id) LIMIT 1;";
                dup.Parameters.AddWithValue("$text", TextDuplicateKey.Normalize(item.Content));
                dup.Parameters.AddWithValue("$id", id);
                if (dup.ExecuteScalar() != null) return false;
            }
            else if (!item.Deleted && item.Kind is "Image" or "File" or "Folder")
            {
                // Prepare a new payload before changing the saved row; keep the old
                // snapshot intact if preparation or the database write fails.
                bool present = storedName.Length > 0 &&
                    (item.Kind == "Image" ? File.Exists(ImagePathFor(storedName)) :
                     item.Kind == "Folder" ? Directory.Exists(Path.Combine(FileStorePath(storedName), SafeItemName(item.Content))) :
                     File.Exists(Path.Combine(FileStorePath(storedName), SafeItemName(item.Content))));
                if (!present || stagedFile != null)
                {
                if (stagedFile == null || !File.Exists(stagedFile)) return false;
                if (new FileInfo(stagedFile).Length > MaxFileBytes) return false;
                storedName = Guid.NewGuid().ToString("N") + (item.Kind == "Image" ? ".png" : "");
                string destination = item.Kind == "Image" ? ImagePathFor(storedName)
                    : Path.Combine(FileStorePath(storedName), SafeItemName(item.Content));
                try
                {
                Directory.CreateDirectory(Path.GetDirectoryName(destination)!);
                if (item.Kind == "Folder")
                {
                    using var archive = ZipFile.OpenRead(stagedFile);
                    long sum = 0;
                    foreach (var entry in archive.Entries)
                    {
                        sum = checked(sum + entry.Length);
                        if (sum > MaxFileBytes) throw new InvalidDataException("Peer folder exceeds 5 GB.");
                    }
                    archive.ExtractToDirectory(destination);
                    if (MeasureFolder(destination, MaxFileBytes) > MaxFileBytes)
                        throw new InvalidDataException("Peer folder snapshot exceeds limit.");
                }
                else File.Copy(stagedFile, destination, false);
                }
                catch
                {
                    if (item.Kind == "Image") { try { File.Delete(destination); } catch { } }
                    else RemoveFileStorePath(FileStorePath(storedName));
                    throw;
                }
                }
            }

            using var cmd = connection.CreateCommand();
            cmd.CommandText = @"INSERT INTO ClipboardHistory
                (Content,CreatedAt,ItemType,ImageFile,ContentHash,IsPinned,SortOrder,UnpinnedSortOrder,
                 IsDeleted,DeletedAt,SyncId,UpdatedAt)
                VALUES ($content,$now,$kind,$file,$hash,$pin,$sort,$unpinnedSort,$deleted,
                    CASE WHEN $deleted=1 THEN $now ELSE NULL END,$id,$now)
                ON CONFLICT(SyncId) DO UPDATE SET
                    Content=excluded.Content,ContentHash=excluded.ContentHash,
                    ImageFile=excluded.ImageFile,
                    IsPinned=excluded.IsPinned,SortOrder=excluded.SortOrder,
                    UnpinnedSortOrder=CASE WHEN excluded.IsPinned=1 THEN
                        COALESCE(excluded.UnpinnedSortOrder, ClipboardHistory.UnpinnedSortOrder,
                            CASE WHEN ClipboardHistory.IsPinned=0 THEN ClipboardHistory.SortOrder END)
                        ELSE NULL END,
                    IsDeleted=excluded.IsDeleted,DeletedAt=excluded.DeletedAt,
                    UpdatedAt=excluded.UpdatedAt;";
            cmd.Parameters.AddWithValue("$content", item.Content);
            cmd.Parameters.AddWithValue("$now", item.UpdatedAt.ToUniversalTime().ToString("O"));
            cmd.Parameters.AddWithValue("$kind", item.Kind);
            cmd.Parameters.AddWithValue("$file", storedName.Length > 0 ? storedName : DBNull.Value);
            cmd.Parameters.AddWithValue("$hash", (object?)item.ContentHash ?? DBNull.Value);
            cmd.Parameters.AddWithValue("$pin", item.Pinned ? 1 : 0);
            cmd.Parameters.AddWithValue("$sort", item.SortOrder);
            cmd.Parameters.AddWithValue("$unpinnedSort", (object?)(item.Pinned ? item.UnpinnedSortOrder : null) ?? DBNull.Value);
            cmd.Parameters.AddWithValue("$deleted", item.Deleted ? 1 : 0);
            cmd.Parameters.AddWithValue("$id", id);
            bool committed = false;
            try
            {
                bool CommitPreparedPayload()
                {
                using var transaction = connection.BeginTransaction();
                // Payload preparation can take seconds. A local edit or permanent
                // deletion committed during that time must win atomically here.
                if (CanCommitPeerVersion(connection, transaction, item, stagedFile != null))
                {
                    cmd.Transaction = transaction;
                    cmd.ExecuteNonQuery();
                    using var clear = connection.CreateCommand();
                    clear.Transaction = transaction;
                    clear.CommandText = "DELETE FROM SyncTombstones WHERE SyncId=$id;";
                    clear.Parameters.AddWithValue("$id", id);
                    clear.ExecuteNonQuery();
                    transaction.Commit();
                    return true;
                }
                return false;
                }
                committed = item.CommitReceive != null ? item.CommitReceive(CommitPreparedPayload) : CommitPreparedPayload();
            }
            catch
            {
                if (storedName != existingFile && storedName.Length > 0)
                {
                    if (item.Kind == "Image") { try { File.Delete(ImagePathFor(storedName)); } catch { } }
                    else RemoveFileStorePath(FileStorePath(storedName));
                }
                throw;
            }
            if (!committed)
            {
                // Release SQLite's writer lock before removing a potentially large folder.
                if (storedName != existingFile) DeletePreparedPeerPayload(item.Kind, storedName);
                return false;
            }
            if (existingFile.Length > 0 && storedName != existingFile)
            {
                if (item.Kind == "Image") { try { File.Delete(ImagePathFor(existingFile)); } catch { } }
                else RemoveFileStorePath(FileStorePath(existingFile));
            }
            return true;
        }

        private bool CanCommitPeerVersion(SqliteConnection connection, SqliteTransaction transaction,
            PeerSyncService.PeerItem item, bool allowPayloadRepair)
        {
            if (!item.Purged && ReadEraseCutoff(connection, transaction) >= item.UpdatedAt) return false;
            using var command = connection.CreateCommand();
            command.Transaction = transaction;
            command.Parameters.AddWithValue("$id", item.Id.ToString("D"));
            command.CommandText = "SELECT UpdatedAt FROM SyncTombstones WHERE SyncId=$id;";
            if (command.ExecuteScalar() is string tomb && DateTime.Parse(tomb).ToUniversalTime() >= item.UpdatedAt) return false;
            command.CommandText = "SELECT UpdatedAt,ImageFile FROM ClipboardHistory WHERE SyncId=$id;";
            using var row = command.ExecuteReader();
            if (!row.Read()) return true;
            DateTime current = DateTime.Parse(row.GetString(0)).ToUniversalTime();
            if (current < item.UpdatedAt) return true;
            if (current > item.UpdatedAt || !allowPayloadRepair || item.Deleted || item.Purged || item.Kind == "Text") return false;
            string name = row.IsDBNull(1) ? "" : row.GetString(1);
            if (name.Length == 0) return true;
            string path = item.Kind == "Image" ? ImagePathFor(name)
                : Path.Combine(FileStorePath(name), SafeItemName(item.Content));
            return item.Kind == "Folder" ? !Directory.Exists(path) : !File.Exists(path);
        }

        private void DeletePreparedPeerPayload(string kind, string storedName)
        {
            if (storedName.Length == 0) return;
            if (kind == "Image") { try { File.Delete(ImagePathFor(storedName)); } catch { } }
            else RemoveFileStorePath(FileStorePath(storedName));
        }

        private async Task SyncPairedDevicesAsync(bool interactive)
        {
            if (peerSync == null || peerSyncBusy) return;
            if (peerSync.PeerCount == 0)
            {
                if (interactive) QueueSyncNotice("P2P", false, 0, 0,
                    T("No paired devices. Pair a device first.", "لا توجد أجهزة مرتبطة. اربط جهازًا أولًا."), manual: true);
                return;
            }
            long revision;
            try { revision = ReadLocalSyncState().Revision; }
            catch(Exception ex) {
                ReportPeerStatus(ex.Message);
                if (interactive) QueueSyncNotice("P2P", false, 0, 0, ex.Message, manual: true);
                return;
            }
            peerTopologySyncPending = false;
            peerSyncBusy = true;
            RefreshForceSyncState();
            try
            {
                bool succeeded = await peerSync.SyncAllAsync(manual: interactive);
                if (succeeded) AcknowledgeLocalSync(revision);
                RefreshPeerSyncStatus();
            }
            catch (Exception ex) {
                ReportPeerStatus(ex.Message);
                if (interactive) QueueSyncNotice("P2P", false, 0, 0, ex.Message, manual: true);
            }
            finally
            {
                peerSyncBusy = false; RefreshForceSyncState();
                try { if (ReadLocalSyncState().Revision > revision || peerTopologySyncPending) ScheduleLocalPeerSync(); }
                catch(Exception ex) { ReportPeerStatus(ex.Message); }
            }
        }

        private async void ResetPairingsButton_Click(object sender, RoutedEventArgs e)
        {
            if (peerSync == null) return;
            if (!await ShowAppDialogAsync(T("Unpair all devices?", "إلغاء ربط جميع الأجهزة؟"),
                T("Existing pairing links will stop working. Other devices keep their local history.",
                    "ستتوقف روابط الربط القديمة عن العمل. تبقى الملفات المحفوظة على الأجهزة الأخرى."),
                T("Unpair", "إلغاء الربط"), destructive: true)) return;
            try
            {
                peerSync.ResetPairings();
                ClosePairingQr();
                RefreshPeerSyncStatus();
            }
            catch (Exception error)
            {
                await ShowAppDialogAsync(T("Could not unpair devices", "تعذر إلغاء ربط الأجهزة"),
                    error.Message, T("OK", "حسنًا"), false);
            }
        }

        private async void CreatePairingButton_Click(object sender, RoutedEventArgs e)
        {
            PulseNavigationButton(CreatePairingButton);
            if (peerSync == null) return;
            try
            {
                string link = peerSync.GetPairingLink();
                currentPairingLink = link;
                using var generator = new QRCodeGenerator();
                using var data = generator.CreateQrCode(link, QRCodeGenerator.ECCLevel.M);
                var graphic = new PngByteQRCode(data).GetGraphic(6);
                using var stream = new MemoryStream(graphic);
                var image = new BitmapImage();
                image.BeginInit();
                image.CacheOption = BitmapCacheOption.OnLoad;
                image.StreamSource = stream;
                image.EndInit();
                image.Freeze();
                PairingQrImage.Source = image;
                pairingDisplayInitialPeerCount = peerSync.PeerCount;
                PairingResultPanel.Visibility = Visibility.Visible;
                PairingResultPanel.BeginAnimation(OpacityProperty, MakeEaseAnimation(0, 1, 200));
                ClosePairingQrButton.Focus();
                ReportPeerStatus("Pairing link ready. Keep ClipVault running on this computer.");
            }
            catch (Exception ex) { await ShowAppDialogAsync(T("Could not create pairing QR", "تعذر إنشاء رمز الربط"), ex.Message, T("OK", "حسنًا"), false); }
        }

        private void ClosePairingQrButton_Click(object sender, RoutedEventArgs e) => ClosePairingQr();

        private void ClosePairingQr()
        {
            PairingResultPanel.BeginAnimation(OpacityProperty, null);
            PairingResultPanel.Visibility = Visibility.Collapsed;
            PairingQrImage.Source = null;
            currentPairingLink = "";
        }

        private void CopyPairingLinkButton_Click(object sender, RoutedEventArgs e)
        {
            if (string.IsNullOrWhiteSpace(currentPairingLink)) return;
            Clipboard.SetText(currentPairingLink);
            // The pairing secret must not be added to clipboard history.
            ignoredClipboardSequence = GetClipboardSequenceNumber();
            lastClipboardSequence = ignoredClipboardSequence;
            ReportPeerStatus("Link copied. Treat it as a secret until pairing finishes.");
        }

        private async void PastePairingLinkButton_Click(object sender, RoutedEventArgs e)
        {
            if (peerSync == null) return;
            PulseNavigationButton(PastePairingLinkButton);
            PastePairingLinkButton.IsEnabled = false;
            try
            {
                string link = Clipboard.GetText().Trim();
                if (!link.StartsWith("clipvault://pair?", StringComparison.OrdinalIgnoreCase))
                    throw new InvalidOperationException(T("Copy a ClipVault pairing link first.", "انسخ رابط ربط ClipVault أولًا."));
                await peerSync.AddPeerAsync(link);
                RefreshPeerSyncStatus();
            }
            catch (Exception ex)
            {
                await ShowAppDialogAsync(T("Could not pair", "تعذر الربط"), ex.Message, T("OK", "حسنًا"), false);
            }
            finally { PastePairingLinkButton.IsEnabled = true; }
        }
        private void ManagePeerSyncButton_Click(object sender, RoutedEventArgs e)
        {
            RefreshPeerSyncStatus();
            UpdateSyncKinds();
            AnimateOverlay(PeerManageOverlay, PeerManagerCard, true);
        }

        private void ClosePeerManageButton_Click(object sender, RoutedEventArgs e)
        {
            AnimateOverlay(PeerManageOverlay, PeerManagerCard, false);
        }

        // Local enabling asks for opt-in. An authenticated incoming setting is applied separately.
        // Pairing can expose *existing* clipboard history, not just future copies.
        private async Task<bool> RequestPeerTextSharingConsentAsync()
        {
            if (preferences.P2PTextSharingConsent) return true;
            bool allow = await ShowAppDialogAsync(
                T("Share clipboard text with paired devices?", "مشاركة النصوص المنسوخة مع الأجهزة المرتبطة؟"),
                T("Pairing can share all existing and future clipboard text with the other device, " +
                  "including private notes, passwords, and tokens. Other devices may keep local copies. " +
                  "Only pair devices you trust.",
                  "قد تتم مشاركة جميع النصوص المحفوظة والجديدة، بما فيها المعلومات الخاصة وكلمات المرور " +
                  "والرموز السرية، مع الجهاز الآخر الذي قد يحتفظ بنسخ منها. " +
                  "اربط فقط الأجهزة الموثوقة."),
                T("Enable text sharing", "تفعيل مشاركة النصوص"));
            if (!allow) return false;
            preferences.P2PTextSharingConsent = true;
            peerSync?.SetContentSetting("Text", true);
            SavePreferences();
            RequestPeerTopologySync();
            UpdateSyncKinds();
            return true;
        }

        private bool CanSyncKind(string kind) => kind switch
        {
            "Text" => preferences.P2PTextSharingConsent,
            "Image" => preferences.SyncPictures,
            "File" or "Folder" => preferences.SyncFiles,
            _ => false
        };

        private async void SyncKinds_Click(object sender, RoutedEventArgs e)
        {
            if (peerSync?.PeerCount is not > 0) { UpdateSyncKinds(); return; }
            if (sender == SyncTextCheckBox && SyncTextCheckBox.IsChecked == true)
            {
                await RequestPeerTextSharingConsentAsync();
                UpdateSyncKinds();
                return;
            }
            if (sender == SyncTextCheckBox)
            {
                preferences.P2PTextSharingConsent = false;
                peerSync?.SetContentSetting("Text", false);
            }
            else if (sender == SyncPicturesCheckBox)
            {
                preferences.SyncPictures = SyncPicturesCheckBox.IsChecked == true;
                peerSync?.SetContentSetting("Pictures", preferences.SyncPictures);
            }
            else if (sender == SyncFilesCheckBox)
            {
                preferences.SyncFiles = SyncFilesCheckBox.IsChecked == true;
                peerSync?.SetContentSetting("Files", preferences.SyncFiles);
            }
            SavePreferences();
            RequestPeerTopologySync();
        }

        private void ApplySyncedContentSettings(IReadOnlyDictionary<string, PeerSyncService.ContentSetting> settings)
        {
            if (settings.Count == 0) return;
            if (settings.TryGetValue("Text", out var text)) preferences.P2PTextSharingConsent = text.Enabled;
            if (settings.TryGetValue("Pictures", out var pictures)) preferences.SyncPictures = pictures.Enabled;
            if (settings.TryGetValue("Files", out var files)) preferences.SyncFiles = files.Enabled;
            SavePreferences();
            UpdateSyncKinds();
        }

        private void UpdateSyncKinds()
        {
            if (SyncTextCheckBox == null) return;
            bool paired = peerSync?.PeerCount > 0;
            SyncTextCheckBox.IsEnabled = SyncPicturesCheckBox.IsEnabled = SyncFilesCheckBox.IsEnabled = paired;
            SyncKindsHeading.Text = T("Sync content", "المحتوى المتزامن");
            SyncKindsDescription.Text = paired
                ? T("Choose what syncs between devices.", "اختر ما يتزامن بين أجهزتك.")
                : T("Pair a device first", "اربط جهازًا أولًا");
            SyncTextCheckBox.Content = T("Text", "النصوص");
            SyncPicturesCheckBox.Content = T("Pictures", "الصور");
            SyncFilesCheckBox.Content = T("Files", "الملفات");
            SyncTextCheckBox.IsChecked = preferences.P2PTextSharingConsent;
            SyncPicturesCheckBox.IsChecked = preferences.SyncPictures;
            SyncFilesCheckBox.IsChecked = preferences.SyncFiles;
        }

        private async void RemoveMeshDeviceButton_Click(object sender, RoutedEventArgs e)
        {
            if (peerSync == null || sender is not Button { Tag: string id }) return;
            if (!await ShowAppDialogAsync(T("Remove trusted device?", "إزالة الجهاز الموثوق؟"),
                T("This ends the pairing between this PC and the selected device. Their other pairings and saved content are kept.",
                  "سينتهي الاقتران بين هذا الكمبيوتر والجهاز المحدد. تبقى الأجهزة الأخرى مقترنة ويبقى المحتوى المحفوظ."),
                T("Remove", "إزالة"), destructive: true)) return;
            try { peerSync.RemoveMeshDevice(id); RefreshPeerSyncStatus(); }
            catch (Exception ex) { ReportPeerStatus(ex.Message); }
        }

        private static void ReportPeerStatus(string message) => System.Diagnostics.Debug.WriteLine(message);

        private void RefreshPeerSyncStatus()
        {
            UpdateSyncKinds();
            if (peerSync == null) return;
            var devices = peerSync.GetPairedDevices();
            PeerDevicesList.ItemsSource = devices.Select(device => new
            {
                device.Name, device.Id,
                RemoveLabel = T("Remove trusted device", "إزالة الجهاز الموثوق"),
                Status = T("Trusted device", "جهاز موثوق"),
                SyncDate = device.LastSeenUtc is DateTime lastSeen
                    ? T("Last sync: ", "آخر مزامنة: ") + lastSeen.ToLocalTime().ToString("dd/MM/yyyy · HH:mm",
                        System.Globalization.CultureInfo.InvariantCulture)
                    : T("Not synced yet", "لم تتم المزامنة بعد")

            }).ToList();
            PeerDevicesEmpty.Visibility = devices.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
            PeerDeviceCount.Text = devices.Count.ToString();
            PeerSubtitle.Text = devices.Count == 0 ? "" : T($"{devices.Count} paired devices", $"{devices.Count} أجهزة مقترنة");
            PeerSubtitle.Visibility = devices.Count == 0 ? Visibility.Collapsed : Visibility.Visible;
            var deviceActionsVisibility = devices.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
            ResetPairingsButton.Visibility = deviceActionsVisibility;

            RefreshForceSyncState();
        }

    }
}
