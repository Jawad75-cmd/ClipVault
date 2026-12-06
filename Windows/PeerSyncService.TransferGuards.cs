using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Linq;
using System.Net;
using System.Runtime.CompilerServices;
using System.Threading;

namespace ClipVault
{
    internal sealed partial class PeerSyncService
    {
        private sealed record TransferPeer(string Id, string Name, long SnapshotStarted);
        private readonly ConditionalWeakTable<CancellationTokenSource, TransferPeer> transferPeers = new();
        private readonly HashSet<(string Peer, Guid Item, string Direction)> peerItemsInFlight = new();
        private readonly Dictionary<(string Peer, Guid Item, string Direction), long> peerItemsCompleted = new();

        private void RegisterTransferPeer(CancellationTokenSource session, string id, string? name,
            string address, long snapshotStarted)
        {
            string label = string.IsNullOrWhiteSpace(name) ? address
                : name.Trim()[..Math.Min(60, name.Trim().Length)] + " · " + address;
            transferPeers.Add(session, new TransferPeer(id, label, snapshotStarted));
        }

        private string IncomingTransferPeerId(string? returnLink, string address)
        {
            if (!string.IsNullOrWhiteSpace(returnLink) && TryReadLink(returnLink, out _)) return DeviceIdentity(returnLink);
            lock (settingsLock)
            {
                var matches = connectionLinks.Where(link => TryReadLink(link, out var peer) && peer.Host == address)
                    .Select(DeviceIdentity).Distinct().ToArray();
                return matches.Length == 1 ? matches[0] : "incoming:" + address;
            }
        }

        private sealed class PeerItemReservation : IDisposable
        {
            private readonly PeerSyncService owner;
            private readonly (string Peer, Guid Item, string Direction) key;
            private bool completed;
            internal PeerItemReservation(PeerSyncService owner, (string, Guid, string) key)
                => (this.owner, this.key) = (owner, key);
            internal void Complete() => completed = true;
            public void Dispose()
            {
                lock (owner.transferLock)
                {
                    owner.peerItemsInFlight.Remove(key);
                    if (!completed) return;
                    // Bound metadata while retaining recent completions long enough
                    // to invalidate snapshots taken by overlapping sync sessions.
                    if (owner.peerItemsCompleted.Count >= 4096)
                        foreach (var old in owner.peerItemsCompleted.OrderBy(x => x.Value).Take(256).ToArray())
                            owner.peerItemsCompleted.Remove(old.Key);
                    owner.peerItemsCompleted[key] = Stopwatch.GetTimestamp();
                }
            }
        }

        private bool TryReservePeerItem(CancellationTokenSource session, PeerItem item, string direction,
            out PeerItemReservation? reservation)
        {
            reservation = null;
            // Direct wire tests/legacy helper calls may lack session metadata.
            // Real incoming and outgoing connections always register it first.
            if (transferPeers == null || !transferPeers.TryGetValue(session, out var peer)) return true;
            var key = (peer.Id, item.Id, direction);
            lock (transferLock)
            {
                if (peerItemsInFlight.Contains(key) ||
                    (peerItemsCompleted.TryGetValue(key, out long finished) && finished >= peer.SnapshotStarted)) return false;
                peerItemsInFlight.Add(key);
                reservation = new PeerItemReservation(this, key);
                return true;
            }
        }
    }
}
