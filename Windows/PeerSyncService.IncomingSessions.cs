using System;
using System.Collections.Generic;
using System.Linq;
using System.Net.Sockets;
using System.Threading;

namespace ClipVault;
internal sealed partial class PeerSyncService
{
    private sealed record IncomingSession(CancellationTokenSource Deadline, byte[] Key, long Epoch)
    {
        internal bool Authorized;
    }
    private readonly Dictionary<TcpClient, IncomingSession> incomingSessions = new();
    private long inboundEpoch;
    private IncomingSession TrackIncoming(TcpClient client, CancellationToken token)
    {
        lock(settingsLock)
        {
            var session = new IncomingSession(CreateSessionDeadline(token), (byte[])hostKey.Clone(), inboundEpoch);
            incomingSessions.Add(client,session);
            return session;
        }
    }
    // Called while holding settingsLock, before a replacement key is visible.
    // Pending peers have no authenticated identity yet, so invalidate the epoch.
    private void CancelPendingIncoming()
    {
        inboundEpoch++;
        foreach(var pair in incomingSessions.Where(x=>!x.Value.Authorized).ToArray())
        {
            try { pair.Value.Deadline.Cancel(); } catch(ObjectDisposedException) { }
            pair.Key.Dispose();
        }
    }
    private void CheckIncomingAuthorization(IncomingSession session, CancellationToken token)
    {
        token.ThrowIfCancellationRequested();
        if (session.Epoch != inboundEpoch) throw new InvalidOperationException("Pairing changed during this connection. Reconnect using the current invitation.");
    }
    private sealed class OutgoingSession : IDisposable
    {
        internal readonly PeerSyncService Owner;
        internal readonly CancellationTokenSource Deadline;
        internal readonly string Id;
        internal readonly long Epoch;
        internal OutgoingSession(PeerSyncService owner, CancellationTokenSource deadline, string id, long epoch)
            => (Owner, Deadline, Id, Epoch) = (owner, deadline, id, epoch);
        public void Dispose() { lock (Owner.settingsLock) Owner.outgoingSessions.Remove(Deadline); }
    }
    private readonly Dictionary<CancellationTokenSource, OutgoingSession> outgoingSessions = new();
    private OutgoingSession TrackOutgoingSession(string link, CancellationTokenSource deadline)
    {
        lock (settingsLock)
        {
            string id = DeviceIdentity(link);
            if (!TryReadLink(link, out var peer) || departedPeers.ContainsKey(id) || meshRevoked.Contains(id) ||
                meshRetired.Contains(Fingerprint(peer.Key)) || !connectionLinks.Any(saved => DeviceIdentity(saved) == id))
                throw new InvalidOperationException("Pairing changed before connecting. Pair again using the current invitation.");
            var session = new OutgoingSession(this, deadline, id, inboundEpoch);
            outgoingSessions.Add(deadline, session);
            return session;
        }
    }
    private void CheckOutgoingAuthorization(OutgoingSession session, CancellationToken token)
    {
        token.ThrowIfCancellationRequested();
        if (session.Epoch != inboundEpoch || departedPeers.ContainsKey(session.Id) || meshRevoked.Contains(session.Id) ||
            !connectionLinks.Any(link => DeviceIdentity(link) == session.Id))
            throw new InvalidOperationException("Pairing changed during this connection. Reconnect using the current invitation.");
    }

}
