using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net;
using System.Security.Cryptography;
using System.Threading;

namespace ClipVault
{
    internal sealed partial class PeerSyncService
    {
        // V1 delegates LAN pairing capabilities over an already authenticated
        // encrypted connection. Joining one member deliberately trusts its mesh.
        private const int MaxMeshPeers = 128;
        private const int MaxMeshRevocations = 4096;
        private readonly HashSet<string> meshRevoked = new(StringComparer.Ordinal);
        private readonly HashSet<string> meshRetired = new(StringComparer.Ordinal);
        private readonly HashSet<string> meshLearned = new(StringComparer.Ordinal);
        private readonly Dictionary<string, DateTime> meshEndpointTimes = new();
        private CancellationTokenSource membershipChanged = new();
        private bool meshMembershipRevoked;
        private string meshDeviceId = Convert.ToHexString(RandomNumberGenerator.GetBytes(32));

        // Stable identity survives invitation-key rotation. Legacy invitations
        // fall back to their capability fingerprint until the peer is upgraded.
        private static string DeviceIdentity(string link)
        {
            if (!TryReadLink(link, out var peer)) return "";
            var uri = new Uri(link);
            foreach (string part in uri.Query.TrimStart('?').Split('&'))
            {
                var parameter = part.Split('=', 2);
                if (parameter.Length == 2 && Uri.UnescapeDataString(parameter[0]).Equals("device", StringComparison.OrdinalIgnoreCase))
                {
                    string id = Uri.UnescapeDataString(parameter[1]);
                    if (IsFingerprint(id)) return id;
                }
            }
            return Fingerprint(peer.Key);
        }
        public event Action? MeshChanged;

        private sealed class MeshPeer
        {
            public string Link { get; set; } = "";
            public string Name { get; set; } = "";
            public DateTime UpdatedAtUtc { get; set; }
        }

        private static string Fingerprint(byte[] key) => Convert.ToHexString(SHA256.HashData(key));
        private static bool IsFingerprint(string? id) => id != null && id.Length == 64 &&
            id.All(c => c is >= '0' and <= '9' or >= 'A' and <= 'F');

        private static bool IsLanHost(string host)
        {
            if (!IPAddress.TryParse(host, out var address)) return false;
            byte[] bytes = address.GetAddressBytes();
            return bytes.Length == 4 && (bytes[0] == 127 || bytes[0] == 10 ||
                (bytes[0] == 172 && bytes[1] is >= 16 and <= 31) ||
                (bytes[0] == 192 && bytes[1] == 168));
        }

        private CancellationTokenSource CreateSessionDeadline(CancellationToken token)
        {
            lock (settingsLock)
            {
                if (meshMembershipRevoked) throw new InvalidOperationException("This device was removed from its trusted mesh. Pair again to rejoin.");
                var deadline = CancellationTokenSource.CreateLinkedTokenSource(token, membershipChanged.Token);
                deadline.CancelAfter(TimeSpan.FromHours(3));
                return deadline;
            }
        }

        private WirePacket CreateManifest(List<PeerItem> own)
        {
            string? returnLink = ReturnPairingLink();
            lock (settingsLock)
            {
                var members = connectionLinks.Where(link => TryReadLink(link, out var peer) &&
                    !meshRevoked.Contains(DeviceIdentity(link)) && !meshRetired.Contains(Fingerprint(peer.Key)) && IsLanHost(peer.Host))
                    .Take(MaxMeshPeers - 1).Select(link =>
                    {
                        TryReadLink(link, out var peer);
                        string id = Fingerprint(peer.Key);
                        return new MeshPeer
                        {
                            Link = link, Name = peerNames.GetValueOrDefault(id, ""),
                            UpdatedAtUtc = meshEndpointTimes.GetValueOrDefault(DeviceIdentity(link), DateTime.UnixEpoch)
                        };
                    }).ToList();
                if (returnLink != null)
                    members.Add(new MeshPeer { Link = returnLink, Name = Environment.MachineName, UpdatedAtUtc = DateTime.UtcNow });
                return new WirePacket
                {
                    Type = "manifest", BinaryMetadataV1 = true, TransferControlV1 = true, ItemAppliedAckV1 = true,
                    ReceivePauses = receivePauses?.ManifestKeys().ToList(), Items = own.Select(x => x.ManifestCopy()).ToList(),
                    ReturnLink = returnLink, AcceptText = canShareText() && AllowsKind("Text"), DeviceName = Environment.MachineName,
                    AcceptImages = AllowsKind("Image"), AcceptFiles = AllowsKind("File"),
                    ContentSettings = contentSettings.Count == 0 ? null : new Dictionary<string, ContentSetting>(contentSettings),
                    SyncScope = CreateSyncScope(),
                    MeshVersion = 1, MeshPeers = members, MeshRevoked = meshRevoked.OrderBy(x => x).ToList(),
                    MeshRetired = meshRetired.OrderBy(x => x).ToList()
                };
            }
        }

        private CancellationTokenSource? AcceptMeshManifest(WirePacket packet)
        {
            if (packet.MeshVersion != 1) return null; // Legacy manifests remain valid.
            if (packet.MeshPeers?.Count > MaxMeshPeers || packet.MeshRevoked?.Count > MaxMeshRevocations || packet.MeshRetired?.Count > MaxMeshRevocations)
                throw new InvalidDataException("Trusted mesh announcement exceeds limits.");
            var revoked = packet.MeshRevoked ?? new List<string>();
            var retired = packet.MeshRetired ?? new List<string>();
            if (revoked.Concat(retired).Any(id => !IsFingerprint(id))) throw new InvalidDataException("Invalid mesh revocation.");
            bool changed = false;
            bool removedSelf;
            CancellationTokenSource? previous = null;
            lock (settingsLock)
            {
                if (meshRevoked.Union(revoked).Count() > MaxMeshRevocations)
                    throw new InvalidDataException("Trusted mesh revocation history is full.");
                if (meshRetired.Union(retired).Count() >= MaxMeshRevocations)
                    throw new InvalidDataException("Trusted mesh retired-key history is full.");
                bool newRevocation = revoked.Any(id => !meshRevoked.Contains(id));
                foreach (string id in revoked) changed |= meshRevoked.Add(id);
                foreach (string id in retired) changed |= meshRetired.Add(id);
                removedSelf = meshRevoked.Contains(meshDeviceId);
                if (removedSelf)
                {
                    meshMembershipRevoked = true;
                    hostingEnabled = false;
                    connectionLinks.Clear();
                    changed = true;
                }
                else
                {
                    // A removed member knew every advertised inbound capability.
                    // Each member rotates once for a NEW revocation. Retirements
                    // propagate separately and never cause an endless rotation loop.
                    if (newRevocation)
                    {
                        meshRetired.Add(Fingerprint(hostKey));
                        hostKey = RandomNumberGenerator.GetBytes(32);
                        previous = membershipChanged;
                        membershipChanged = new CancellationTokenSource();
                    }
                    changed |= connectionLinks.RemoveAll(link => TryReadLink(link, out var peer) &&
                        (meshRevoked.Contains(DeviceIdentity(link)) || meshRetired.Contains(Fingerprint(peer.Key)))) > 0;
                    string ownId = meshDeviceId;
                    foreach (var member in packet.MeshPeers ?? new List<MeshPeer>())
                    {
                        if (member == null || member.Link == null || member.Link.Length > 1024 ||
                            !TryReadLink(member.Link, out var peer) || !IsLanHost(peer.Host)) continue;
                        string id = DeviceIdentity(member.Link);
                        if (id == ownId || departedPeers.ContainsKey(id) || meshRevoked.Contains(id) || meshRetired.Contains(Fingerprint(peer.Key))) continue;
                        DateTime stamp = member.UpdatedAtUtc.ToUniversalTime();
                        if (stamp > DateTime.UtcNow.AddMinutes(5)) continue;
                        string? existing = connectionLinks.FirstOrDefault(link => TryReadLink(link, out var old) && DeviceIdentity(link) == id);
                        if (existing != null && stamp <= meshEndpointTimes.GetValueOrDefault(id, DateTime.UnixEpoch)) continue;
                        if (existing == member.Link)
                        {
                            meshEndpointTimes[id] = stamp;
                            continue;
                        }
                        if (existing == null && connectionLinks.Count >= MaxMeshPeers - 1) continue;
                        if (existing != null) connectionLinks.Remove(existing);
                        else meshLearned.Add(id);
                        connectionLinks.Add(member.Link);
                        meshEndpointTimes[id] = stamp;
                        if (!string.IsNullOrWhiteSpace(member.Name))
                            peerNames[Fingerprint(peer.Key)] = member.Name.Trim()[..Math.Min(member.Name.Trim().Length, 60)];
                        changed |= existing != member.Link;
                    }
                }
                if (changed) Save();
            }
            if (removedSelf)
            {
                membershipChanged.Cancel();
                Report("This device was removed from its trusted mesh. Pair again to rejoin.");
                MeshChanged?.Invoke();
                throw new OperationCanceledException("Mesh membership revoked.");
            }
            if (changed)
            {
                Report("Trusted device mesh updated automatically.");
                MeshChanged?.Invoke();
            }
            return previous;
        }

        public void RemoveMeshDevice(string id)
        {
            if (!IsFingerprint(id)) return;
            lock (settingsLock)
            {
                string? link = connectionLinks.FirstOrDefault(value => DeviceIdentity(value) == id);
                if (link == null || !TryReadLink(link, out var peer)) return;
                byte[] replacementKey = RandomNumberGenerator.GetBytes(32);
                QueueDeparture(link, replacementKey);
                RemoveLocalPairing(id, Fingerprint(peer.Key), replacementKey: replacementKey);
            }
            CancelPeerSessions(id);
            StartDepartureDelivery();
            MeshChanged?.Invoke();
            Report("Device unpaired. Other trusted relationships are preserved.");
        }
    }
}
