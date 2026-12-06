using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Threading;
using System.Threading.Tasks;

namespace ClipVault
{
    internal sealed partial class PeerSyncService
    {
        private sealed record Departure(Guid Id, string Link, string SenderId, string SenderKeyFingerprint,
            DateTime? CreatedUtc = null, string? ReplacementKey = null);
        private readonly Dictionary<string, DateTime> explicitPairings = new(StringComparer.Ordinal);
        private readonly List<Departure> pendingDepartures = new();
        private readonly Dictionary<string, string> departedPeers = new(StringComparer.Ordinal);
        private readonly HashSet<string> confirmedPairings = new(StringComparer.Ordinal);
        private readonly SemaphoreSlim departureGate = new(1, 1);
        private Timer? departureRetry;

        private void QueueDeparture(string link, byte[]? replacementKey = null)
        {
            if (!TryReadLink(link, out _) || pendingDepartures.Any(x => x.Link == link && x.SenderId == meshDeviceId)) return;
            pendingDepartures.Add(new Departure(Guid.NewGuid(), link, meshDeviceId, Fingerprint(hostKey), DateTime.UtcNow,
                replacementKey == null ? null : Fingerprint(replacementKey)));
        }

        private void StartDepartureDelivery()
        {
            lock (settingsLock)
            {
                if (disposed || pendingDepartures.Count == 0) return;
                departureRetry ??= new Timer(_ => _ = DeliverDeparturesAsync(), null,
                    Timeout.InfiniteTimeSpan, Timeout.InfiniteTimeSpan);
                departureRetry.Change(TimeSpan.Zero, TimeSpan.FromSeconds(20));
            }
        }

        private async Task DeliverDeparturesAsync()
        {
            if (!await departureGate.WaitAsync(0)) return;
            try
            {
                Departure[] pending;
                lock (settingsLock) pending = pendingDepartures.OrderByDescending(x => x.CreatedUtc).ToArray();
                foreach (var departure in pending)
                {
                    if (disposed || !TryReadLink(departure.Link, out var target)) continue;
                    try
                    {
                        if (!await SendDepartureAsync(departure, target)) continue;
                        lock (settingsLock)
                        {
                            if (!pendingDepartures.Remove(departure)) continue;
                            try { Save(); }
                            catch { pendingDepartures.Add(departure); throw; }
                        }
                    }
                    catch (Exception error) when (error is IOException or SocketException or OperationCanceledException
                        or ObjectDisposedException or System.Security.Cryptography.CryptographicException or System.Text.Json.JsonException
                        or UnauthorizedAccessException)
                    {
                        // Keep the saved notice until a peer acknowledges it.
                    }
                }
                lock (settingsLock)
                    if (pendingDepartures.Count == 0 && !disposed)
                        departureRetry?.Change(Timeout.InfiniteTimeSpan, Timeout.InfiniteTimeSpan);
            }
            finally { departureGate.Release(); }
        }

        private async Task<bool> SendDepartureAsync(Departure departure, (string Host, int Port, byte[] Key) target)
        {
            bool reset;
            lock (settingsLock) reset = departure.SenderId != meshDeviceId;
            using (var client = new TcpClient())
            using (var timeout = CancellationTokenSource.CreateLinkedTokenSource(stopping.Token))
            {
                timeout.CancelAfter(TimeSpan.FromSeconds(5));
                await client.ConnectAsync(IPAddress.Parse(target.Host), target.Port, timeout.Token);
                try
                {
                    using var stream = client.GetStream();
                    var wire = await HandshakeAsync(stream, target.Key, true, timeout.Token);
                    await SendJsonAsync(stream, wire, new WirePacket
                    {
                        Type = "departure", DepartureId = departure.Id,
                        DepartureSender = departure.SenderId, DepartureKey = departure.SenderKeyFingerprint,
                        DepartureReset = reset, DepartureAt = departure.CreatedUtc, DepartureReplacementKey = departure.ReplacementKey
                    }, timeout.Token);
                    var ack = await ReceiveJsonAsync(stream, wire, timeout.Token);
                    if (ack.Type == "departure-ack" && ack.DepartureId == departure.Id) return true;
                }
                catch (IOException) when (!stopping.IsCancellationRequested) { }
                catch (OperationCanceledException) when (!stopping.IsCancellationRequested) { }
            }

            return false;
        }

        private static byte[] AndroidDepartureFrame(Departure departure)
        {
            var notice = new Dictionary<string, object>
            {
                ["Type"] = "manifest", ["MeshVersion"] = 1, ["Items"] = Array.Empty<PeerItem>(),
                ["AcceptText"] = false, ["AcceptImages"] = false, ["AcceptFiles"] = false,
                ["MeshRetired"] = new[] { departure.SenderKeyFingerprint },
                ["MeshRevoked"] = new[] { departure.SenderId }, ["MeshDeparture"] = departure.SenderId
            };
            return System.Text.Json.JsonSerializer.SerializeToUtf8Bytes(notice);
        }

        private static bool IsAndroidDepartureAcknowledged(WirePacket response, Departure departure) =>
            response.Type == "manifest" && response.MeshRevoked?.Contains(departure.SenderId) == true;

        private async Task ReceiveDepartureAsync(WirePacket packet, Stream stream, WireSession key, CancellationToken token)
        {
            if (packet.DepartureId is not Guid notice || notice == Guid.Empty ||
                !IsFingerprint(packet.DepartureSender) || !IsFingerprint(packet.DepartureKey)) return;
            string sender = packet.DepartureSender!;
            string fingerprint = packet.DepartureKey!;
            bool changed = false;
            lock (settingsLock)
            {
                if (!departedPeers.TryGetValue(sender, out var existing) ||
                    (existing != fingerprint && existing != packet.DepartureReplacementKey))
                {
                    string? link = connectionLinks.FirstOrDefault(value => TryReadLink(value, out var peer) &&
                        DeviceIdentity(value) == sender && (Fingerprint(peer.Key) == fingerprint ||
                        (packet.DepartureAt is DateTime departedAt &&
                         departedAt > explicitPairings.GetValueOrDefault(sender) &&
                         Fingerprint(peer.Key) == packet.DepartureReplacementKey)));
                    if (link == null) return;
                    TryReadLink(link, out var matched);
                    RemoveLocalPairing(sender, Fingerprint(matched.Key), rotateKey: !packet.DepartureReset);
                    changed = true;
                }
            }
            if (changed)
            {
                CancelPeerSessions(sender);
                MeshChanged?.Invoke();
            }
            await SendJsonAsync(stream, key, new WirePacket { Type = "departure-ack", DepartureId = notice }, token);
        }

        private void RemoveLocalPairing(string id, string fingerprint, bool rotateKey = true, byte[]? replacementKey = null)
        {
            CancelPendingIncoming();
            connectionLinks.RemoveAll(link => DeviceIdentity(link) == id);
            departedPeers[id] = fingerprint;
            confirmedPairings.Remove(id);
            meshLearned.Remove(id);
            meshEndpointTimes.Remove(id);
            peerNames.Remove(fingerprint);
            peerLastSeenUtc.Remove(fingerprint);
            // Revoke the shared inbound capability without advertising a mesh ban.
            if (rotateKey) hostKey = replacementKey ?? System.Security.Cryptography.RandomNumberGenerator.GetBytes(32);
            Save();
        }

        private void CancelPeerSessions(string id)
        {
            lock (settingsLock)
            {
                foreach (var session in outgoingSessions.Values.Where(value => value.Id == id).ToArray())
                    try { session.Deadline.Cancel(); } catch (ObjectDisposedException) { }
                foreach (var session in transferPeers)
                    if (session.Value.Id == id)
                        try { session.Key.Cancel(); } catch (ObjectDisposedException) { }
            }
        }

        private void RecordExplicitPairing(string id)
        {
            lock (settingsLock)
            {
                explicitPairings[id] = DateTime.UtcNow;
                pendingDepartures.RemoveAll(notice => DeviceIdentity(notice.Link) == id);
                Save();
            }
        }

        private void ConfirmPairing(string? link)
        {
            if (link == null || !TryReadLink(link, out _)) return;
            bool changed;
            lock (settingsLock)
            {
                string id = DeviceIdentity(link);
                if (!connectionLinks.Any(saved => DeviceIdentity(saved) == id)) return;
                if (meshLearned.Contains(id)) return;
                changed = confirmedPairings.Add(id);
                if (changed) Save();
            }
            if (changed) PairingSucceeded?.Invoke();
        }
    }
}
