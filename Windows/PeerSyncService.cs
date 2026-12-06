using System;
using System.Buffers.Binary;
using System.Diagnostics;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;

namespace ClipVault
{
    // Local-network pairing and authenticated encrypted direct transfer.
    // Clipboard content is exchanged only over authenticated direct device connections.
    // A peer must be reachable on the LAN; this is not an internet relay or NAT traversal service.
    internal sealed partial class PeerSyncService : IDisposable
    {
        internal sealed class PeerItem
        {
            // Local-only commit arbitration; never serialized or copied onto the wire.
            internal Func<Func<bool>, bool>? CommitReceive { get; set; }
            internal bool NoSemanticChange { get; set; }
            public Guid Id { get; set; }
            public string Kind { get; set; } = "Text";
            public string Content { get; set; } = "";
            public bool Pinned { get; set; }
            public bool Deleted { get; set; }
            public bool Purged { get; set; }
            public long SortOrder { get; set; }
            public long? UnpinnedSortOrder { get; set; }
            public string? ContentHash { get; set; }
            public DateTime UpdatedAt { get; set; }
            public string? LocalPath { get; set; } // Local-only; never put on wire.
            public string DisplayName { get; set; } = ""; // Optional basename; ignored by older peers.
            public bool IsDirectory { get; set; }
            // Manifest only: distinguishes an actual saved payload from a database-only record.
            public bool HasPayload { get; set; }
            public string? StateHash { get; set; }
            private string SemanticStateHash() => Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(
                string.Join("\n", Kind, Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(Content))).ToLowerInvariant(),
                    (ContentHash ?? "").ToLowerInvariant(), Pinned ? "1" : "0", Deleted ? "1" : "0", Purged ? "1" : "0",
                    SortOrder.ToString(System.Globalization.CultureInfo.InvariantCulture))))).ToLowerInvariant();
            public PeerItem ManifestCopy() => new()
            {
                Id = Id, Kind = Kind, UpdatedAt = UpdatedAt, Purged = Purged,
                Deleted = Deleted, ContentHash = ContentHash,
                StateHash = SemanticStateHash(),
                HasPayload = LocalPath != null &&
                    (IsDirectory ? Directory.Exists(LocalPath) : File.Exists(LocalPath))
            };
            public PeerItem PublicCopy() => new()
            {
                Id = Id, Kind = Kind, Content = Content, Pinned = Pinned, Deleted = Deleted,
                Purged = Purged, SortOrder = SortOrder, UnpinnedSortOrder = UnpinnedSortOrder, ContentHash = ContentHash,
                UpdatedAt = UpdatedAt,
                DisplayName = !string.IsNullOrWhiteSpace(LocalPath)
                    ? Path.GetFileName(LocalPath.TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar))
                    : DisplayName
            };
        }

        private sealed class WirePacket
        {
            public WirePacket() { }
            public string Type { get; set; } = "";
            public List<PeerItem>? Items { get; set; }
            public PeerItem? Item { get; set; }
            public long Length { get; set; }
            public bool BinaryMetadataV1 { get; set; }
            public bool ItemAppliedAckV1 { get; set; }
            public bool? Applied { get; set; }
            public bool MetadataOnly { get; set; }
            public bool TransferControlV1 { get; set; }
            public List<string>? ReceivePauses { get; set; }
            public string? TransferToken { get; set; }
            public string? PayloadSha256 { get; set; }
            // Encrypted, authenticated invitation allowing the other PC to sync back.
            public string? ReturnLink { get; set; }
            public bool ExplicitPair { get; set; }
            public bool? PairingAccepted { get; set; }
            public string? PairingError { get; set; }
            public bool AcceptText { get; set; } // Both peers must consent before text transfer.
            public bool? AcceptImages { get; set; }
            public bool? AcceptFiles { get; set; }
            public string? DeviceName { get; set; }
            public int MeshVersion { get; set; }
            public List<MeshPeer>? MeshPeers { get; set; }
            public List<string>? MeshRevoked { get; set; }
            public List<string>? MeshRetired { get; set; }
            public Dictionary<string, ContentSetting>? ContentSettings { get; set; }
            public Dictionary<string, SyncScopeSetting>? SyncScope { get; set; }
            public DateTime? ErasedThrough { get; set; }
            public Guid? DepartureId { get; set; }
            public bool DepartureReset { get; set; }
            public DateTime? DepartureAt { get; set; }
            public string? DepartureReplacementKey { get; set; }
            public string? DepartureSender { get; set; }
            public string? DepartureKey { get; set; }
        }

        private sealed class SavedPeerSettings
        {
            public SavedPeerSettings() { }
            public List<Departure> PendingDepartures { get; set; } = new();
            public Dictionary<string, string> DepartedPeers { get; set; } = new();
            public List<string>? ConfirmedPairings { get; set; }
            public Dictionary<string, DateTime> ExplicitPairings { get; set; } = new();
            public Dictionary<string, ContentSetting> ContentSettings { get; set; } = new();
            public List<string> MeshRevoked { get; set; } = new();
            public List<string> MeshRetired { get; set; } = new();
            public List<string> MeshLearned { get; set; } = new();
            public Dictionary<string, DateTime> MeshEndpointTimes { get; set; } = new();
            public string MeshDeviceId { get; set; } = "";
            public bool MeshMembershipRevoked { get; set; }
            public string HostKey { get; set; } = "";
            public List<string> Connections { get; set; } = new();
            public Dictionary<string,string> PeerNames { get; set; } = new();
            public Dictionary<string, DateTime> PeerLastSeenUtc { get; set; } = new();
            public bool HostingEnabled { get; set; }
            public DateTime? LastSuccessfulSyncUtc { get; set; }
            public int LastSentCount { get; set; }
            public int LastReceivedCount { get; set; }
        }

        private readonly string storageFile;
        private readonly int configuredPort;
        private readonly IPAddress listenAddress;
        private readonly Func<string?> localAddress;
        private readonly Func<Task<List<PeerItem>>> snapshot;
        private readonly Func<PeerItem, string?, Task<bool>> import;
        private readonly Func<bool> canShareText;
        internal Func<string, bool>? CanSyncKind { private get; set; }
        private bool AllowsKind(string kind) => CanSyncKind?.Invoke(kind) ?? true;
        private static bool PeerAcceptsKind(WirePacket peer, string kind) => kind switch
        {
            "Text" => peer.AcceptText,
            "Image" => peer.AcceptImages != false,
            "File" or "Folder" => peer.AcceptFiles != false,
            _ => false
        };

        private readonly SemaphoreSlim outgoingLock = new(1, 1);
        private readonly CancellationTokenSource stopping = new();
        private readonly List<string> connectionLinks = new();
        private readonly Dictionary<string,string> peerNames = new();
        private readonly Dictionary<string, DateTime> peerLastSeenUtc = new();
        public sealed record PairedDeviceInfo(string Name, string Address, DateTime? LastSeenUtc, string Id, bool Discovered);
        public List<PairedDeviceInfo> GetPairedDevices()
        {
            lock (settingsLock)
            {
                return connectionLinks.Where(link => TryReadLink(link, out _))
                    .Select(link =>
                    {
                        TryReadLink(link, out var peer);
                        string key = Convert.ToHexString(SHA256.HashData(peer.Key));
                        string display = peerNames.TryGetValue(key, out var name) && !string.IsNullOrWhiteSpace(name)
                            ? name : "Device " + key[..6];
                        return new PairedDeviceInfo(display, peer.Host,
                            peerLastSeenUtc.TryGetValue(key, out var seen) ? seen : null, DeviceIdentity(link), meshLearned.Contains(DeviceIdentity(link)));
                    }).GroupBy(p => p.Id).Select(g => g.First()).ToList();
            }
        }
        private TcpListener? server;
        private Task? serverLoop;
        private byte[] hostKey;
        private const int Port = 49731;
        private const int MaxFrame = 4 * 1024 * 1024;
        private const int ChunkSize = 48 * 1024;
        private const long MaxBinary = 5L * 1024 * 1024 * 1024;
        private bool disposed;
        private bool hostingEnabled;
        private readonly object settingsLock = new();
        private DateTime? lastSuccessfulSyncUtc;
        private int lastSentCount;
        private int lastReceivedCount;
        public DateTime? LastSuccessfulSyncUtc { get { lock (settingsLock) return lastSuccessfulSyncUtc; } }
        public bool HostingEnabled => hostingEnabled;
        public int LastSentCount { get { lock (settingsLock) return lastSentCount; } }
        public int LastReceivedCount { get { lock (settingsLock) return lastReceivedCount; } }

        internal sealed record SyncReport(bool Succeeded, string Remote, int Sent,
            int Received, string? Error = null, bool Manual = false);
        // Identified transfer snapshots: independent progress avoids competing writers
        // when uploads and downloads arrive from multiple peer sessions.
        internal sealed record TransferProgress(Guid TransferId, Guid ItemId, string Direction,
            string Kind, string Name, long Bytes, long TotalBytes, TimeSpan Elapsed, string Stage,
            string PeerId = "", string PeerName = "");
        private readonly object transferLock = new();
        private readonly Dictionary<Guid, (Guid ItemId, string Direction, CancellationTokenSource Session)> activeTransfers = new();
        // An explicit user stop suspends automatic re-upload of that item in this process.
        private readonly HashSet<Guid> pausedUploads = new();
        private readonly HashSet<Guid> pausedDownloads = new();
        public event Action<TransferProgress>? TransferChanged;
        public event Action<bool>? SessionActivityChanged;
        private static string TransferName(PeerItem item)
        {
            string path = !string.IsNullOrWhiteSpace(item.DisplayName)
                ? item.DisplayName : item.LocalPath ?? "";
            string name = Path.GetFileName(path.TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar));
            return string.IsNullOrWhiteSpace(name) ? item.Kind + " " + item.Id.ToString("N")[..8]
                : name[..Math.Min(name.Length, 140)];
        }
        private void PublishProgress(Guid id, string direction, PeerItem item,
            long bytes, long total, Stopwatch watch, string stage)
        {
            TransferPeer? peer = null;
            lock (transferLock)
                if (activeTransfers.TryGetValue(id, out var active)) transferPeers?.TryGetValue(active.Session, out peer);
            var progress = new TransferProgress(id, item.Id, direction, item.Kind,
                TransferName(item), bytes, total, watch.Elapsed, stage, peer?.Id ?? "", peer?.Name ?? "");
            RememberTransferProgress(progress);
            TransferChanged?.Invoke(progress);
        }
        private void BeginTransfer(Guid id, PeerItem item, string direction, CancellationTokenSource session)
        {
            lock (transferLock) activeTransfers[id] = (item.Id, direction, session);
        }
        private void EndTransfer(Guid id)
        {
            lock (transferLock) activeTransfers.Remove(id);
        }
        public bool CancelTransfer(Guid id)
        {
            return PauseAndCancelOperation(id);
        }
        public void CancelAllTransfers()
        {
            Guid[] ids;
            lock (transferLock) ids = activeTransfers.Keys.ToArray();
            foreach (Guid id in ids) CancelTransfer(id);
        }
        private bool IsPausedUpload(Guid id) { lock (transferLock) return pausedUploads.Contains(id); }
        // Manual retry is explicit: background retries keep cancelled items paused.
        public void AllowManualRetry()
        {
            receivePauses?.Clear();
            lock (transferLock) { pausedUploads.Clear(); pausedDownloads.Clear(); }
        }
        public event Action<SyncReport>? SyncFinished;
        public event Action<string>? StatusChanged;
        public int PeerCount { get { lock (settingsLock) return connectionLinks.Count; } }
        public string PairedDeviceNames
        {
            get
            {
                lock (settingsLock)
                {
                    return string.Join(", ", connectionLinks.Select(link =>
                    {
                        if (!TryReadLink(link, out var peer)) return "Device";
                        string fingerprint = Convert.ToHexString(SHA256.HashData(peer.Key));
                        return peerNames.TryGetValue(fingerprint, out var name) && name.Length > 0
                            ? name : "Device " + fingerprint[..6];
                    }).Distinct().Take(5));
                }
            }
        }
        public bool Listening => server != null;

        public PeerSyncService(string storageFile, Func<Task<List<PeerItem>>> snapshot,
            Func<PeerItem, string?, Task<bool>> import, Func<bool> canShareText,
            int listenPort = Port, Func<string?>? localAddress = null, IPAddress? listenAddress = null)
        {
            this.storageFile = storageFile;
            receivePauses = new TransferPausePolicy(Path.Combine(Path.GetDirectoryName(Path.GetFullPath(storageFile))!, "receive-pauses.json"));
            stagingFiles = new PeerStagingStore(Path.Combine(Path.GetDirectoryName(Path.GetFullPath(storageFile))!, "PeerStaging"));
            this.configuredPort = listenPort;
            this.listenAddress = listenAddress ?? IPAddress.Any;
            this.localAddress = localAddress ?? GetPreferredLanAddress;
            this.snapshot = snapshot;
            this.import = import;
            this.canShareText = canShareText;
            SavedPeerSettings settings;
            try
            {
                var encrypted = File.ReadAllBytes(storageFile);
                settings = JsonSerializer.Deserialize<SavedPeerSettings>(
                    DeviceKeyProtection.UnprotectBytes(encrypted)) ?? new();
            }
            catch { settings = new(); }
            try { hostKey = Convert.FromBase64String(settings.HostKey); }
            catch { hostKey = Array.Empty<byte>(); }
            if (hostKey.Length != 32) hostKey = RandomNumberGenerator.GetBytes(32);
            foreach (string id in (settings.MeshRevoked ?? new()).Where(IsFingerprint).Take(MaxMeshRevocations)) meshRevoked.Add(id);
            foreach (string id in (settings.MeshRetired ?? new()).Where(IsFingerprint).Take(MaxMeshRevocations)) meshRetired.Add(id);
            foreach (string id in (settings.MeshLearned ?? new()).Where(IsFingerprint).Take(MaxMeshPeers)) meshLearned.Add(id);
            foreach (var pair in settings.MeshEndpointTimes ?? new()) meshEndpointTimes[pair.Key] = pair.Value;
            if (IsFingerprint(settings.MeshDeviceId)) meshDeviceId = settings.MeshDeviceId;
            meshMembershipRevoked = settings.MeshMembershipRevoked || meshRevoked.Contains(meshDeviceId);
            hostingEnabled = settings.HostingEnabled && !meshMembershipRevoked;
            lastSuccessfulSyncUtc = settings.LastSuccessfulSyncUtc;
            lastSentCount = settings.LastSentCount;
            lastReceivedCount = settings.LastReceivedCount;
            foreach (var pair in settings.PeerNames ?? new Dictionary<string,string>())
                peerNames[pair.Key] = pair.Value;
            foreach (var pair in settings.PeerLastSeenUtc ?? new Dictionary<string, DateTime>())
                peerLastSeenUtc[pair.Key] = pair.Value;
            foreach (var pair in settings.DepartedPeers ?? new())
                if (IsFingerprint(pair.Key) && IsFingerprint(pair.Value)) departedPeers[pair.Key] = pair.Value;
            foreach (var pair in settings.ExplicitPairings ?? new())
                if (IsFingerprint(pair.Key)) explicitPairings[pair.Key] = pair.Value;
            pendingDepartures.AddRange((settings.PendingDepartures ?? new()).Where(x => TryReadLink(x.Link, out _)));
            var pendingRemovalIds = pendingDepartures.Where(notice => notice.SenderId == meshDeviceId)
                .Select(notice => DeviceIdentity(notice.Link)).ToHashSet(StringComparer.Ordinal);
            foreach (string link in settings.Connections)
                if (TryReadLink(link, out var savedPeer) && !meshMembershipRevoked &&
                    !pendingRemovalIds.Contains(DeviceIdentity(link)) && !departedPeers.ContainsKey(DeviceIdentity(link)) &&
                    !meshRevoked.Contains(DeviceIdentity(link)) && !meshRetired.Contains(Fingerprint(savedPeer.Key)))
                    connectionLinks.Add(link);
            foreach (var pair in settings.ContentSettings ?? new())
                if (ContentKinds.Contains(pair.Key)) contentSettings[pair.Key] = pair.Value;
            confirmedPairings.UnionWith(settings.ConfirmedPairings ?? connectionLinks.Select(DeviceIdentity).ToList());
            Save();
            StartDepartureDelivery();
        }

        private void Save()
        {
            lock (settingsLock)
            {
                var payload = JsonSerializer.SerializeToUtf8Bytes(new SavedPeerSettings
                {
                    PendingDepartures = pendingDepartures.ToList(),
                    DepartedPeers = new Dictionary<string, string>(departedPeers),
                    ConfirmedPairings = confirmedPairings.ToList(),
                    ExplicitPairings = new Dictionary<string, DateTime>(explicitPairings),
                    ContentSettings = new Dictionary<string, ContentSetting>(contentSettings),
                    MeshRevoked = meshRevoked.ToList(), MeshRetired = meshRetired.ToList(), MeshLearned = meshLearned.ToList(),
                    MeshEndpointTimes = new Dictionary<string, DateTime>(meshEndpointTimes),
                    MeshDeviceId = meshDeviceId, MeshMembershipRevoked = meshMembershipRevoked,
                    HostKey = Convert.ToBase64String(hostKey), Connections = connectionLinks.ToList(),
                    PeerNames = new Dictionary<string,string>(peerNames),
                    PeerLastSeenUtc = new Dictionary<string, DateTime>(peerLastSeenUtc),
                    HostingEnabled = hostingEnabled, LastSuccessfulSyncUtc = lastSuccessfulSyncUtc,
                    LastSentCount = lastSentCount, LastReceivedCount = lastReceivedCount
                });
                Directory.CreateDirectory(Path.GetDirectoryName(storageFile)!);
                string tmp = storageFile + ".tmp";
                File.WriteAllBytes(tmp, DeviceKeyProtection.ProtectBytes(payload));
                File.Move(tmp, storageFile, true);
            }
        }

        private void RecordSuccess(string target, int sent, int received, bool manual = false)
        {
            lock (settingsLock)
            {
                lastSuccessfulSyncUtc = DateTime.UtcNow;
                lastSentCount = sent;
                lastReceivedCount = received;
                Save();
            }
            Report($"Synced with {target}: uploaded {sent}, downloaded {received} item(s).");
            SyncFinished?.Invoke(new SyncReport(true, target, sent, received, Manual: manual));
        }

        private void Report(string message) => StatusChanged?.Invoke(message);

        public void StartListening()
        {
            lock (settingsLock)
            {
            if (server != null || disposed || meshMembershipRevoked) return;
            try
            {
                server = new TcpListener(listenAddress, configuredPort);
                server.Start(5);
                serverLoop = AcceptLoopAsync(server, stopping.Token);
                Report("Listening for paired devices on this local network.");
            }
            catch (SocketException ex)
            {
                server = null;
                Report("Cannot accept connections: " + ex.Message);
            }
            }
        }

        private async Task AcceptLoopAsync(TcpListener listener, CancellationToken token)
        {
            while (!token.IsCancellationRequested)
            {
                try
                {
                    var client = await listener.AcceptTcpClientAsync(token);
                    try { TrackIncoming(client, token); } catch { client.Dispose(); throw; }
                    _ = Task.Run(async () =>
                    {
                        try { await ReceiveConnectionAsync(client, token); }
                        catch (OperationCanceledException) { Report("Incoming transfer cancelled."); }
                        catch (Exception ex)
                        {
                            Report("Incoming sync failed: " + ex.Message);
                            SyncFinished?.Invoke(new SyncReport(false, "incoming device", 0, 0, ex.Message));
                        }
                        finally { client.Dispose(); }
                    });
                }
                catch (OperationCanceledException) { break; }
                catch (ObjectDisposedException) { break; }
                catch (SocketException ex) { Report("Pairing listener: " + ex.Message); break; }
            }
        }

        // LAN-only in ClipVault 1.1.1. Internet sync is intentionally not offered.
        public string GetPairingLink()
        {
            lock (settingsLock)
            {
                if (meshMembershipRevoked)
                {
                    hostKey = RandomNumberGenerator.GetBytes(32);
                    meshDeviceId = Convert.ToHexString(RandomNumberGenerator.GetBytes(32));
                    meshMembershipRevoked = false;
                    membershipChanged.Dispose();
                    membershipChanged = new CancellationTokenSource();
                }
                hostingEnabled = true;
                Save();
            }
            StartListening();
            if (server == null) throw new InvalidOperationException("Pairing listener is not running.");
            string ip = localAddress()
                ?? throw new InvalidOperationException("No private IPv4 network found. Connect to local Wi-Fi or Ethernet.");
            return $"clipvault://pair?host={Uri.EscapeDataString(ip)}&port={((IPEndPoint)server.LocalEndpoint).Port}&key={Uri.EscapeDataString(ToUrlBase64(hostKey))}&device={meshDeviceId}";
        }

        private static string? GetPreferredLanAddress()
        {
            var addresses = NetworkInterface.GetAllNetworkInterfaces()
                .Where(x => x.OperationalStatus == OperationalStatus.Up &&
                    x.NetworkInterfaceType is NetworkInterfaceType.Wireless80211 or NetworkInterfaceType.Ethernet)
                .OrderBy(x => x.NetworkInterfaceType == NetworkInterfaceType.Wireless80211 ? 0 : 1)
                .ThenBy(x => x.Description.Contains("Virtual", StringComparison.OrdinalIgnoreCase) ? 1 : 0)
                .SelectMany(x => x.GetIPProperties().UnicastAddresses)
                .Select(x => x.Address)
                .Where(x => x.AddressFamily == AddressFamily.InterNetwork)
                .Select(x => x.ToString()).ToList();
            return addresses.FirstOrDefault(x => x.StartsWith("192.168.") || x.StartsWith("10."))
                ?? addresses.FirstOrDefault(x => x.StartsWith("172.") && int.TryParse(x.Split('.')[1], out int n) && n >= 16 && n <= 31);
        }

        private static string ToUrlBase64(byte[] data) =>
            Convert.ToBase64String(data).TrimEnd('=').Replace('+', '-').Replace('/', '_');

        private static bool TryReadLink(string link, out (string Host, int Port, byte[] Key) peer)
        {
            peer = default;
            if (!Uri.TryCreate(link.Trim(), UriKind.Absolute, out var uri) ||
                uri.Scheme != "clipvault" || uri.Host != "pair") return false;
            var parts = uri.Query.TrimStart('?').Split('&', StringSplitOptions.RemoveEmptyEntries)
                .Select(p => p.Split('=', 2))
                .Where(p => p.Length == 2)
                .Select(p => (Name: Uri.UnescapeDataString(p[0]), Value: Uri.UnescapeDataString(p[1]))).ToList();
            if (parts.Select(p => p.Name).Distinct(StringComparer.OrdinalIgnoreCase).Count() != parts.Count) return false;
            var parameters = parts.ToDictionary(p => p.Name, p => p.Value, StringComparer.OrdinalIgnoreCase);
            if (!parameters.TryGetValue("host", out string? host) ||
                !IPAddress.TryParse(host, out var ip) || ip.AddressFamily != AddressFamily.InterNetwork ||
                !parameters.TryGetValue("port", out var portText) ||
                !int.TryParse(portText, out int port) || port is < 1024 or > 65535 ||
                !parameters.TryGetValue("key", out var encodedKey)) return false;
            byte[] key;
            try
            {
                string base64 = encodedKey.Replace('-', '+').Replace('_', '/');
                base64 = base64.PadRight((base64.Length + 3) / 4 * 4, '=');
                key = Convert.FromBase64String(base64);
            }
            catch { return false; }
            if (key.Length != 32) return false;
            peer = (ip.ToString(), port, key);
            return true;
        }

        private void RememberReciprocalPeer(string? returnLink, string? remoteName = null)
        {
            if (string.IsNullOrWhiteSpace(returnLink) || !TryReadLink(returnLink, out var newPeer)) return;
            bool addedOrUpdated;
            lock (settingsLock)
            {
                string id = Fingerprint(newPeer.Key);
                string deviceId = DeviceIdentity(returnLink);
                if (departedPeers.ContainsKey(deviceId) || meshRevoked.Contains(deviceId) || meshRetired.Contains(id) || deviceId == meshDeviceId || meshMembershipRevoked) return;
                addedOrUpdated = !connectionLinks.Contains(returnLink);
                if (addedOrUpdated) meshEndpointTimes[deviceId] = DateTime.UnixEpoch;
                // Avoid duplicates if a PC changes its IP address. Host secret identifies its pairing.
                connectionLinks.RemoveAll(old => TryReadLink(old, out var peer) &&
                    (CryptographicOperations.FixedTimeEquals(peer.Key, newPeer.Key) || DeviceIdentity(old) == deviceId));
                connectionLinks.Add(returnLink);
                string fingerprint = Convert.ToHexString(SHA256.HashData(newPeer.Key));
                if (!string.IsNullOrWhiteSpace(remoteName))
                    peerNames[fingerprint] = remoteName.Trim()[..Math.Min(remoteName.Trim().Length, 60)];
                peerLastSeenUtc[fingerprint] = DateTime.UtcNow;
                Save();
            }
            if (addedOrUpdated) MeshChanged?.Invoke();
            Report("Both devices are now paired for two-way sync.");
        }

        private string? ReturnPairingLink()
        {
            lock (settingsLock) { if (meshMembershipRevoked) return null; }
            try { return GetPairingLink(); }
            catch { return null; }
        }

        public void ResetPairings()
        {
            lock (settingsLock)
            {
                foreach (string link in connectionLinks) QueueDeparture(link);
                // Persist recipients and the pre-rotation sender identity first.
                Save();
                CancelPendingIncoming();
                connectionLinks.Clear();
                confirmedPairings.Clear();
                meshLearned.Clear();
                meshEndpointTimes.Clear();
                membershipChanged.Cancel();
                membershipChanged.Dispose();
                membershipChanged = new CancellationTokenSource();
                meshMembershipRevoked = false;
                meshDeviceId = Convert.ToHexString(RandomNumberGenerator.GetBytes(32));
                peerNames.Clear();
                peerLastSeenUtc.Clear();
                hostKey = RandomNumberGenerator.GetBytes(32);
                hostingEnabled = false;
                Save();
            }
            StartDepartureDelivery();
            Report("Pairing links have been revoked. Create a new link to pair devices again.");
        }

        public async Task AddPeerAsync(string link)
        {
            link = link.Trim();
            if (!TryReadLink(link, out var updated))
                throw new ArgumentException("Invalid pairing link. Copy the complete link from the other device.");

            string id = DeviceIdentity(link);
            bool alreadyPaired;
            string? departedKey;
            lock (settingsLock)
            {
                if (meshRevoked.Contains(id) || meshRetired.Contains(Fingerprint(updated.Key)))
                    throw new InvalidOperationException("This invitation has been revoked. Create a new pairing QR on the other device.");
                departedPeers.TryGetValue(id, out departedKey);
                if (departedKey == Fingerprint(updated.Key))
                    throw new InvalidOperationException("This invitation has been revoked. Create a new pairing QR on the other device.");
                if (id == meshDeviceId) throw new ArgumentException("Cannot pair this device with itself.");
                alreadyPaired = connectionLinks.Any(saved => DeviceIdentity(saved) == id);
                departedPeers.Remove(id);
                connectionLinks.RemoveAll(old => TryReadLink(old, out var other) &&
                    (CryptographicOperations.FixedTimeEquals(other.Key, updated.Key) || DeviceIdentity(old) == id));
                meshLearned.Remove(id);
                meshEndpointTimes[id] = DateTime.UtcNow;
                connectionLinks.Add(link);
                Save();
            }

            try
            {
                await Task.Run(() => SyncOneAsync(link, stopping.Token, true, explicitPair: true), stopping.Token);
                RecordExplicitPairing(id);
                MeshChanged?.Invoke();
            }
            catch (Exception ex)
            {
                lock (settingsLock)
                {
                    if (!alreadyPaired && !confirmedPairings.Contains(id))
                    {
                        connectionLinks.Remove(link);
                        meshEndpointTimes.Remove(id);
                        if (departedKey != null) departedPeers[id] = departedKey;
                        Save();
                    }
                }
                SyncFinished?.Invoke(new SyncReport(false, "new paired device", 0, 0, ex.Message, true));
                throw;
            }
        }

        private string SyncDeviceName(string link)
        {
            lock (settingsLock)
            {
                if (!TryReadLink(link, out var peer)) return "Unknown device";
                string key = Convert.ToHexString(SHA256.HashData(peer.Key));
                return peerNames.TryGetValue(key, out var name) && !string.IsNullOrWhiteSpace(name) ? name : "Device " + key[..6];
            }
        }
        public async Task<bool> SyncAllAsync(bool manual = false)
        {
            if (disposed || meshMembershipRevoked) return false;
            if (manual) AllowManualRetry();
            if (!await outgoingLock.WaitAsync(0)) return false;
            bool succeeded = true;
            try
            {
                string[] links;
                lock (settingsLock) links = connectionLinks.ToArray();
                foreach (string link in links)
                {
                    try { await Task.Run(() => SyncOneAsync(link, stopping.Token, manual), stopping.Token); }
                    catch (OperationCanceledException) { succeeded = false; Report("Transfer cancelled."); SyncFinished?.Invoke(new SyncReport(false, SyncDeviceName(link), 0, 0, "Transfer cancelled", manual)); }
                    catch (Exception ex)
                    {
                        succeeded = false;
                        Report("Peer offline or unreachable: " + ex.Message);
                        SyncFinished?.Invoke(new SyncReport(false, SyncDeviceName(link), 0, 0, ex.Message, manual));
                    }
                }
            }
            finally { outgoingLock.Release(); }
            return succeeded;
        }

        private async Task SyncOneAsync(string link, CancellationToken token, bool manual = false, bool explicitPair = false)
        {
            SessionActivityChanged?.Invoke(true);
            try { await SyncOneCoreAsync(link, token, manual, explicitPair); }
            finally { SessionActivityChanged?.Invoke(false); }
        }

        private async Task SyncOneCoreAsync(string link, CancellationToken token, bool manual = false, bool explicitPair = false)
        {
            if (!TryReadLink(link, out var peer)) throw new InvalidDataException("Invalid saved peer link.");
            lock (settingsLock)
                if (departedPeers.ContainsKey(DeviceIdentity(link)) || meshRevoked.Contains(DeviceIdentity(link)) ||
                    meshRetired.Contains(Fingerprint(peer.Key))) return;
            using var client = new TcpClient();
            using var sessionDeadline = CreateSessionDeadline(token);
            // Register before connect/handshake/snapshot; unpair must cancel this
            // session even before transfer progress has a peer registration.
            using var authorization = TrackOutgoingSession(link, sessionDeadline);
            token = sessionDeadline.Token;
            using var closeOnCancellation = token.Register(() => client.Dispose());
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(token);
            timeout.CancelAfter(TimeSpan.FromSeconds(30));
            await client.ConnectAsync(IPAddress.Parse(peer.Host), peer.Port, timeout.Token);
            using NetworkStream stream = client.GetStream();
            var wire = await HandshakeAsync(stream, peer.Key, true, token);
            long snapshotStarted = Stopwatch.GetTimestamp();
            var own = (await snapshot().WaitAsync(token)).Where(item => IsAfterErase(item) && AllowsKind(item.Kind)).ToList();
            Task sendManifest;
            lock (settingsLock)
            {
                CheckOutgoingAuthorization(authorization, token);
                var manifest = CreateManifestForPeer(own, link);
                manifest.ExplicitPair = explicitPair;
                // Start disclosure under the same lock as the epoch check and
                // invitation snapshot. A later unpair cancels the tracked socket.
                sendManifest = SendJsonAsync(stream, wire, manifest, token);
            }
            await sendManifest;
            var remotePacket = await ReceiveJsonAsync(stream, wire, token);
            if (remotePacket.Type != "manifest" || remotePacket.Items == null)
                throw new InvalidDataException("Invalid peer sync manifest.");
            if (explicitPair && remotePacket.PairingAccepted == false)
                throw new InvalidOperationException(remotePacket.PairingError ?? "The other device rejected pairing.");
            RegisterTransferPeer(sessionDeadline, DeviceIdentity(link), remotePacket.DeviceName,
                peer.Host + ":" + peer.Port, snapshotStarted);
            SetTransferControls(sessionDeadline, remotePacket.TransferControlV1, remotePacket.ItemAppliedAckV1);
            RememberReciprocalPeer(remotePacket.ReturnLink, remotePacket.DeviceName);
            await AcceptControlsAsync(remotePacket, IsTrustedControlPeer(link), token);
            using (var retiredSessions = AcceptMeshManifest(remotePacket)) retiredSessions?.Cancel();
            token.ThrowIfCancellationRequested();
            var remoteById = remotePacket.Items.ToDictionary(x => x.Id);
            int sent = 0;
            foreach (var item in own.Where(x => IsAfterErase(x) && IsNewer(x, remoteById) &&
                AllowsKind(x.Kind) && PeerAcceptsKind(remotePacket, x.Kind) &&
                !HasEquivalentTextWithDifferentId(x, remoteById) && !IsPausedUpload(x.Id) && !RemoteReceivePaused(x, remotePacket)))
            {
                if (await SendItemAsync(stream, wire, item, CanReusePayload(item, remotePacket, remoteById), sessionDeadline) &&
                    !HasSameSemanticState(item, remoteById)) sent++;
            }
            await SendJsonAsync(stream, wire, new WirePacket { Type = "done" }, token);
            int received = await ReceiveItemsAsync(stream, wire, sessionDeadline);
            ConfirmPairing(remotePacket.ReturnLink ?? link);
            RecordSuccess(peer.Host, sent, received, manual);
        }

        private async Task ReceiveConnectionAsync(TcpClient client, CancellationToken token)
        {
            SessionActivityChanged?.Invoke(true);
            IncomingSession incoming;
            lock (settingsLock)
                incoming = incomingSessions.TryGetValue(client, out var tracked) ? tracked : TrackIncoming(client, token);
            using var closeOnCancellation = incoming.Deadline.Token.Register(() => client.Dispose());
            try { await ReceiveConnectionCoreAsync(client, incoming.Deadline.Token); }
            finally
            {
                lock(settingsLock) incomingSessions.Remove(client);
                incoming.Deadline.Dispose();
                SessionActivityChanged?.Invoke(false);
            }
        }

        private async Task ReceiveConnectionCoreAsync(TcpClient client, CancellationToken token)
        {
            IncomingSession incoming;
            lock(settingsLock) incoming = incomingSessions[client];
            var sessionDeadline = incoming.Deadline;
            token = sessionDeadline.Token;
            client.ReceiveTimeout = 60000;
            client.SendTimeout = 60000;
            byte[] sessionKey;
            lock (settingsLock) sessionKey = incoming.Key;
            using NetworkStream stream = client.GetStream();
            long snapshotStarted = Stopwatch.GetTimestamp();
            var wire = await HandshakeAsync(stream, sessionKey, false, token);
            using var firstMessageDeadline = CancellationTokenSource.CreateLinkedTokenSource(token);
            firstMessageDeadline.CancelAfter(TimeSpan.FromSeconds(5));
            var remotePacket = await ReceiveJsonAsync(stream, wire, firstMessageDeadline.Token);
            if (remotePacket.Type == "transfer-cancel")
            {
                lock (settingsLock) { CheckIncomingAuthorization(incoming, token); incoming.Authorized = true; }
                await AcceptTransferCancelAsync(remotePacket, stream, wire, token);
                return;
            }
            if (remotePacket.Type == "departure")
            {
                lock(settingsLock) { CheckIncomingAuthorization(incoming,token); incoming.Authorized = true; }
                await ReceiveDepartureAsync(remotePacket, stream, wire, token);
                return;
            }
            if (remotePacket.Type != "manifest" || remotePacket.Items == null)
                throw new InvalidDataException("Invalid pairing secret or handshake.");
            string? pairingError = null;
            lock (settingsLock)
            {
                CheckIncomingAuthorization(incoming,token);
                if (remotePacket.ReturnLink is string returnLink && TryReadLink(returnLink, out var offered))
                {
                    string id = DeviceIdentity(returnLink);
                    string fingerprint = Fingerprint(offered.Key);
                    if (meshRevoked.Contains(id) || meshRetired.Contains(fingerprint))
                        pairingError = "The other device identity or invitation was previously revoked.";
                    else if (departedPeers.TryGetValue(id, out var formerKey))
                    {
                        if (remotePacket.ExplicitPair && fingerprint != formerKey) departedPeers.Remove(id);
                        else pairingError = "This pairing was ended. Use a new invitation to pair again.";
                    }
                }
                else pairingError = "The other device did not provide a valid return invitation.";
            }
            if (pairingError != null)
            {
                if (!remotePacket.ExplicitPair) throw new InvalidDataException(pairingError);
                await SendJsonAsync(stream, wire, new WirePacket
                {
                    Type = "manifest", Items = new(), PairingAccepted = false, PairingError = pairingError
                }, token);
                return;
            }
            lock(settingsLock)
            {
                CheckIncomingAuthorization(incoming, token);
                if (!remotePacket.ExplicitPair && !connectionLinks.Any(link => DeviceIdentity(link) == DeviceIdentity(remotePacket.ReturnLink!)))
                    throw new InvalidDataException("Unknown device. Pair explicitly using a current invitation.");
                incoming.Authorized = true;
            }
            string address = (client.Client.RemoteEndPoint as IPEndPoint)?.Address.ToString() ?? "unknown peer";
            RegisterTransferPeer(sessionDeadline, IncomingTransferPeerId(remotePacket.ReturnLink, address),
                remotePacket.DeviceName, address, snapshotStarted);
            SetTransferControls(sessionDeadline, remotePacket.TransferControlV1, remotePacket.ItemAppliedAckV1);
            await AcceptControlsAsync(remotePacket, IsTrustedControlPeer(remotePacket.ReturnLink), token);
            var own = (await snapshot()).Where(item => IsAfterErase(item) && AllowsKind(item.Kind)).ToList();
            RememberReciprocalPeer(remotePacket.ReturnLink, remotePacket.DeviceName);
            // Advertise the replacement invitation over this authenticated session
            // before invalidating sessions that used the retired inbound key.
            using (var retiredSessions = AcceptMeshManifest(remotePacket))
            {
                try
                {
                    var response = CreateManifestForPeer(own, remotePacket.ReturnLink);
                    if (remotePacket.ExplicitPair)
                    {
                        response.PairingAccepted = IsTrustedControlPeer(remotePacket.ReturnLink);
                        if (response.PairingAccepted == false) response.PairingError = "The other device did not save the pairing.";
                        else RecordExplicitPairing(DeviceIdentity(remotePacket.ReturnLink!));
                    }
                    lock(settingsLock) CheckIncomingAuthorization(incoming, token);
                    await SendJsonAsync(stream, wire, response, token);
                    if (response.PairingAccepted == false) return;
                }
                finally { retiredSessions?.Cancel(); }
            }
            token.ThrowIfCancellationRequested();
            int received = await ReceiveItemsAsync(stream, wire, sessionDeadline);
            var remoteById = remotePacket.Items.ToDictionary(x => x.Id);
            int sent = 0;
            foreach (var item in own.Where(x => IsAfterErase(x) && IsNewer(x, remoteById) &&
                AllowsKind(x.Kind) && PeerAcceptsKind(remotePacket, x.Kind) &&
                !HasEquivalentTextWithDifferentId(x, remoteById) && !IsPausedUpload(x.Id) && !RemoteReceivePaused(x, remotePacket)))
            {
                if (await SendItemAsync(stream, wire, item, CanReusePayload(item, remotePacket, remoteById), sessionDeadline) &&
                    !HasSameSemanticState(item, remoteById)) sent++;
            }
            await SendJsonAsync(stream, wire, new WirePacket { Type = "done" }, token);
            ConfirmPairing(remotePacket.ReturnLink);
            RecordSuccess("paired incoming device", sent, received);
        }

        private static bool HasEquivalentTextWithDifferentId(PeerItem local, Dictionary<Guid, PeerItem> remote)
        {
            if (local.Kind != "Text" || local.Deleted || local.Purged ||
                string.IsNullOrEmpty(local.ContentHash) || remote.ContainsKey(local.Id)) return false;
            return remote.Values.Any(x => x.Kind == "Text" && !x.Deleted && !x.Purged &&
                string.Equals(x.ContentHash, local.ContentHash, StringComparison.OrdinalIgnoreCase));
        }

        private static bool HasSameSemanticState(PeerItem local, Dictionary<Guid, PeerItem> remote) =>
            remote.TryGetValue(local.Id, out var other) && !string.IsNullOrEmpty(other.StateHash) && local.ManifestCopy().StateHash == other.StateHash &&
                (local.Kind == "Text" || local.Deleted || local.Purged ||
                 !string.IsNullOrEmpty(local.ContentHash) && other.HasPayload);
        private static bool IsNewer(PeerItem local, Dictionary<Guid, PeerItem> remote)
        {
            if (!remote.TryGetValue(local.Id, out var other)) return true;
            if (local.UpdatedAt > other.UpdatedAt.AddMilliseconds(1)) return true;
            // Repair a peer that has matching image/file metadata but no actual local content.
            bool binary = local.Kind is "Image" or "File" or "Folder";
            return binary && !local.Purged && !local.Deleted &&
                local.ManifestCopy().HasPayload && !other.HasPayload &&
                local.UpdatedAt >= other.UpdatedAt.AddMilliseconds(-1);
        }

        private static bool CanReusePayload(PeerItem item, WirePacket manifest, Dictionary<Guid, PeerItem> remote) =>
            manifest.BinaryMetadataV1 && item.Kind is "Image" or "File" or "Folder" && !item.Deleted && !item.Purged &&
            remote.TryGetValue(item.Id, out var existing) && existing.Kind == item.Kind &&
            // Trash retains its private payload: restoring changes metadata only
            // when the receiver still has the same known content fingerprint.
            !existing.Purged && existing.HasPayload && !string.IsNullOrEmpty(item.ContentHash) &&
            string.Equals(item.ContentHash, existing.ContentHash, StringComparison.OrdinalIgnoreCase);

        private async Task<bool> SendItemAsync(Stream stream, WireSession key, PeerItem item, bool metadataOnly,
            CancellationTokenSource session)
        {
            if (!TryReservePeerItem(session, item, "upload", out var reservation))
            {
                Report("Already synchronizing this item with this device; duplicate upload skipped.");
                return false;
            }
            CancellationToken token = session.Token;
            string? sendPath = null;
            bool temp = false;
            Guid transferId = Guid.Empty;
            var progressClock = Stopwatch.StartNew();
            long size = 0, transferred = 0;
            try
            {
                if (!metadataOnly && !item.Purged && !item.Deleted && item.Kind is "Image" or "File" or "Folder")
                {
                    if (item.LocalPath == null) return false;
                    if (item.IsDirectory)
                    {
                        if (!Directory.Exists(item.LocalPath)) return false;
                        sendPath = stagingFiles?.CreatePath() ?? Path.Combine(Path.GetTempPath(), "cv-p2p-" + Guid.NewGuid().ToString("N") + ".zip");
                        temp = true; // Clean up even if ZIP preparation fails halfway.
                        await Task.Run(() => System.IO.Compression.ZipFile.CreateFromDirectory(
                            item.LocalPath, sendPath, System.IO.Compression.CompressionLevel.Fastest, false), token);
                    }
                    else
                    {
                        sendPath = item.LocalPath;
                        if (!File.Exists(sendPath)) return false;
                    }
                }
                size = sendPath != null ? new FileInfo(sendPath).Length : 0;
                if (size > MaxBinary) throw new InvalidOperationException("File exceeds 5 GB transfer limit.");
                string? payloadHash = sendPath == null ? null : await PayloadDigestAsync(sendPath, token);
                if (sendPath != null)
                {
                    transferId = Guid.NewGuid();
                    BeginTransfer(transferId, item, "upload", session);
                    ConfigureTransfer(transferId, item, "upload", session,
                        SupportsTransferControls(session) ? transferId.ToString("N") : null, payloadHash);
                    PublishProgress(transferId, "upload", item, 0, size, progressClock, "active");
                }
                await SendJsonAsync(stream, key, new WirePacket
                {
                    Type = "item", Item = item.PublicCopy(), Length = size, MetadataOnly = metadataOnly,
                    PayloadSha256 = payloadHash,
                    TransferToken = sendPath != null && SupportsTransferControls(session) ? transferId.ToString("N") : null
                }, token);
                if (sendPath != null && SupportsTransferControls(session))
                {
                    var ready = await ReceiveJsonAsync(stream, key, token);
                    if (ready.TransferToken != transferId.ToString("N")) throw new InvalidDataException("Invalid receive readiness token.");
                    if (ready.Type == "payload-cancelled")
                    {
                        PublishProgress(transferId, "upload", item, 0, size, progressClock, "cancelled");
                        return false;
                    }
                    if (ready.Type != "payload-ready") throw new InvalidDataException("Receiver did not accept the payload.");
                }
                if (sendPath != null)
                {
                    long lastUpdateTicks = 0;
                    await using var input = File.OpenRead(sendPath);
                    var bytes = new byte[ChunkSize];
                    int count;
                    while ((count = await input.ReadAsync(bytes, token)) > 0)
                    {
                        await SendFrameAsync(stream, key, bytes.AsMemory(0, count), token, ChunkContext(item.Id, transferred));
                        transferred += count;
                        if (progressClock.ElapsedMilliseconds - lastUpdateTicks >= 120 || transferred == size)
                        {
                            lastUpdateTicks = progressClock.ElapsedMilliseconds;
                            if (transferId != Guid.Empty)
                                PublishProgress(transferId, "upload", item, transferred, size, progressClock, "active");
                        }
                    }
                }
                bool applied = true;
                bool appliedAck = SupportsAppliedAck(session);
                if (sendPath != null || appliedAck)
                {
                    var acknowledgement = await ReceiveJsonAsync(stream, key, token);
                    if (acknowledgement.Type != (sendPath != null ? "payload-ok" : "item-result") || acknowledgement.Item?.Id != item.Id ||
                        (sendPath != null && !string.Equals(acknowledgement.PayloadSha256, payloadHash, StringComparison.OrdinalIgnoreCase)) ||
                        (appliedAck && acknowledgement.Applied == null))
                        throw new InvalidDataException("Peer did not verify the complete payload.");
                    if (appliedAck) applied = acknowledgement.Applied == true;
                }
                if (transferId != Guid.Empty)
                {
                    lock (transferLock)
                    {
                        if (TransferCancelled(transferId)) throw new OperationCanceledException("Upload stopped before completion.");
                        if (transferOperations.TryGetValue(transferId, out var operation)) operation.Committed = true;
                        PublishProgress(transferId, "upload", item, size, size, progressClock, "completed");
                    }
                }
                reservation?.Complete();
                return applied;
            }
            catch (OperationCanceledException)
            {
                if (transferId != Guid.Empty)
                    PublishProgress(transferId, "upload", item, transferred, size, progressClock, "cancelled");
                throw;
            }
            catch
            {
                if (transferId != Guid.Empty)
                    PublishProgress(transferId, "upload", item, transferred, size, progressClock, TransferCancelled(transferId) ? "cancelled" : "failed");
                throw;
            }
            finally
            {
                if (transferId != Guid.Empty) EndTransfer(transferId);
                reservation?.Dispose();
                if (temp && sendPath != null) try { File.Delete(sendPath); } catch { }
            }
        }

        private async Task<int> ReceiveItemsAsync(Stream stream, WireSession key, CancellationTokenSource session)
        {
            CancellationToken token = session.Token;
            int received = 0;
            while (true)
            {
                var packet = await ReceiveJsonAsync(stream, key, token);
                if (packet.Type == "done") return received;
                if (packet.Type != "item" || packet.Item == null || packet.Length < 0 || packet.Length > MaxBinary)
                    throw new InvalidDataException("Invalid peer item.");
                string? temp = null;
                Guid transferId = Guid.Empty;
                var watch = Stopwatch.StartNew();
                long downloaded = 0;
                PeerItemReservation? reservation = null;
                bool paused = ReceivePaused(packet.Item, packet.PayloadSha256);
                bool controlled = SupportsTransferControls(session) && !packet.MetadataOnly &&
                    !packet.Item.Deleted && !packet.Item.Purged && packet.Item.Kind is "Image" or "File" or "Folder";
                if (controlled && !Guid.TryParse(packet.TransferToken, out _)) throw new InvalidDataException("Missing payload operation token.");
                bool skipped = !AllowsKind(packet.Item.Kind) || paused ||
                    !TryReservePeerItem(session, packet.Item, "download", out reservation);
                if (controlled && skipped)
                {
                    reservation?.Dispose();
                    await SendJsonAsync(stream, key, new WirePacket { Type = "payload-cancelled", TransferToken = packet.TransferToken }, token);
                    continue;
                }
                if (paused) throw new OperationCanceledException("Payload reception is paused until manual retry.");
                try
                {
                    bool binary = !packet.Item.Deleted && !packet.Item.Purged &&
                        packet.Item.Kind is "Image" or "File" or "Folder";
                    if ((!binary || packet.MetadataOnly) && packet.Length != 0) throw new InvalidDataException("Unexpected item payload.");
                    if (binary && !packet.MetadataOnly && (packet.PayloadSha256 == null || packet.PayloadSha256.Length != 64 || !packet.PayloadSha256.All(Uri.IsHexDigit)))
                        throw new InvalidDataException("Missing payload SHA-256.");
                    if (packet.MetadataOnly && (!binary || packet.Length != 0))
                        throw new InvalidDataException("Invalid binary metadata update.");
                    if (packet.Length > 0 || (binary && !packet.MetadataOnly))
                    {
                        if (!skipped)
                        {
                            transferId = Guid.NewGuid();
                            BeginTransfer(transferId, packet.Item, "download", session);
                            ConfigureTransfer(transferId, packet.Item, "download", session, controlled ? packet.TransferToken : null, packet.PayloadSha256);
                            PublishProgress(transferId, "download", packet.Item, 0, packet.Length, watch, "active");
                            temp = stagingFiles?.CreatePath() ?? Path.Combine(Path.GetTempPath(), "cv-p2p-recv-" + Guid.NewGuid().ToString("N"));
                        }
                        long lastUpdateTicks = 0;
                        // A cancelled item is drained without touching the database or
                        // writing a partial file, keeping the legacy wire stream aligned.
                        await using var file = skipped ? null : new FileStream(temp!, FileMode.CreateNew,
                            FileAccess.Write, FileShare.None, ChunkSize, FileOptions.Asynchronous);
                        if (controlled) await SendJsonAsync(stream, key, new WirePacket { Type = "payload-ready", TransferToken = packet.TransferToken }, token);
                        using var digest = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
                        long pending = packet.Length;
                        while (pending > 0)
                        {
                            if (!skipped) ThrowIfReceivePaused(transferId, packet.Item, packet.PayloadSha256);
                            byte[] chunk = await ReceiveFrameAsync(stream, key, token, ChunkContext(packet.Item.Id, downloaded));
                            if (chunk.Length == 0 || chunk.Length > pending || chunk.Length > ChunkSize)
                                throw new InvalidDataException("Invalid direct-transfer chunk.");
                            digest.AppendData(chunk);
                            if (file != null) await file.WriteAsync(chunk, token);
                            pending -= chunk.Length;
                            downloaded += chunk.Length;
                            if (!skipped && (watch.ElapsedMilliseconds - lastUpdateTicks >= 120 || pending == 0))
                            {
                                lastUpdateTicks = watch.ElapsedMilliseconds;
                                PublishProgress(transferId, "download", packet.Item, downloaded,
                                    packet.Length, watch, "active");
                            }
                        }
                        if (!Convert.ToHexString(digest.GetHashAndReset()).Equals(packet.PayloadSha256, StringComparison.OrdinalIgnoreCase))
                            throw new InvalidDataException("Payload SHA-256 verification failed.");
                    }
                    if (temp != null && !string.Equals(await PayloadDigestAsync(temp, token), packet.PayloadSha256, StringComparison.OrdinalIgnoreCase))
                        throw new InvalidDataException("Staged payload SHA-256 verification failed.");
                    token.ThrowIfCancellationRequested();
                    if (!skipped) ThrowIfReceivePaused(transferId, packet.Item, packet.PayloadSha256);
                    if (transferId != Guid.Empty)
                        packet.Item.CommitReceive = commit => CommitReceivedTransfer(transferId, commit);
                    bool applied = !skipped && AllowsKind(packet.Item.Kind) && await import(packet.Item, temp);
                    if (applied)
                    {
                        if (!packet.Item.NoSemanticChange) received++;
                        reservation?.Complete();
                    }
                    if (binary && !packet.MetadataOnly || SupportsAppliedAck(session))
                        await SendJsonAsync(stream, key, new WirePacket { Type = binary && !packet.MetadataOnly ? "payload-ok" : "item-result", Item = new PeerItem { Id = packet.Item.Id }, PayloadSha256 = packet.PayloadSha256, Applied = applied && !packet.Item.NoSemanticChange }, token);
                    if (transferId != Guid.Empty)
                        PublishProgress(transferId, "download", packet.Item, downloaded,
                            packet.Length, watch, "completed");
                }
                catch (OperationCanceledException)
                {
                    if (transferId != Guid.Empty)
                        PublishProgress(transferId, "download", packet.Item, downloaded,
                            packet.Length, watch, "cancelled");
                    throw;
                }
                catch
                {
                    if (transferId != Guid.Empty)
                        PublishProgress(transferId, "download", packet.Item, downloaded,
                            packet.Length, watch, TransferCancelled(transferId) ? "cancelled" : "failed");
                    throw;
                }
                finally
                {
                    if (transferId != Guid.Empty) EndTransfer(transferId);
                    reservation?.Dispose();
                    if (temp != null) try { File.Delete(temp); } catch { }
                }
            }
        }

        private static async Task SendJsonAsync(Stream stream, WireSession key, WirePacket payload, CancellationToken token)
            => await SendFrameAsync(stream, key, JsonSerializer.SerializeToUtf8Bytes(payload), token);

        private static async Task<WirePacket> ReceiveJsonAsync(Stream stream, WireSession key, CancellationToken token)
        {
            byte[] bytes = await ReceiveFrameAsync(stream, key, token);
            return JsonSerializer.Deserialize<WirePacket>(bytes)
                ?? throw new InvalidDataException("Peer returned invalid JSON.");
        }

        private static async Task SendFrameAsync(Stream stream, WireSession key, ReadOnlyMemory<byte> data, CancellationToken token, string context = "")
        {
            if (data.Length > MaxFrame - 28) throw new InvalidDataException("Direct-sync frame too large.");
            if (key.SendSequence == ulong.MaxValue) throw new InvalidDataException("Frame sequence exhausted.");
            byte[] nonce = new byte[12];
            BinaryPrimitives.WriteUInt64BigEndian(nonce.AsSpan(4), key.SendSequence);
            byte[] cipher = new byte[data.Length];
            byte[] tag = new byte[16];
            using (var aes = new AesGcm(key.SendKey, 16)) aes.Encrypt(nonce, data.Span, cipher, tag, key.Aad(true, context));
            key.SendSequence++;
            byte[] header = new byte[4];
            BinaryPrimitives.WriteInt32BigEndian(header, 28 + cipher.Length);
            await stream.WriteAsync(header, token);
            await stream.WriteAsync(nonce, token);
            await stream.WriteAsync(tag, token);
            await stream.WriteAsync(cipher, token);
        }

        private static async Task<byte[]> ReceiveFrameAsync(Stream stream, WireSession key, CancellationToken token, string context = "")
        {
            byte[] header = new byte[4];
            await stream.ReadExactlyAsync(header, token);
            int length = BinaryPrimitives.ReadInt32BigEndian(header);
            if (length < 28 || length > MaxFrame) throw new InvalidDataException("Invalid direct-sync packet size.");
            byte[] frame = new byte[length];
            await stream.ReadExactlyAsync(frame, token);
            byte[] plain = new byte[length - 28];
            byte[] expectedNonce = new byte[12];
            BinaryPrimitives.WriteUInt64BigEndian(expectedNonce.AsSpan(4), key.ReceiveSequence);
            if (key.ReceiveSequence == ulong.MaxValue || !CryptographicOperations.FixedTimeEquals(expectedNonce, frame.AsSpan(0,12)))
                throw new InvalidDataException("Out-of-order direct-sync frame.");
            using (var aes = new AesGcm(key.ReceiveKey, 16))
                aes.Decrypt(frame.AsSpan(0, 12), frame.AsSpan(28), frame.AsSpan(12, 16), plain, key.Aad(false, context));
            key.ReceiveSequence++;
            return plain;
        }

        public void Dispose()
        {
            if (disposed) return;
            disposed = true;
            departureRetry?.Dispose();
            stopping.Cancel();
            server?.Stop();
            // Sessions release the outgoing gate asynchronously after cancellation.
            // Do not dispose it while a session can still execute its finally block.
            membershipChanged.Cancel();
            stopping.Dispose();
            stagingFiles?.Dispose();
        }
    }
}
