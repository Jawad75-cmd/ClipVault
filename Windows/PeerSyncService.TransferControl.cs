using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net.Sockets;
using System.Runtime.CompilerServices;
using System.Threading;
using System.Threading.Tasks;

namespace ClipVault;

internal sealed partial class PeerSyncService
{
    private readonly TransferPausePolicy receivePauses;
    private readonly PeerStagingStore stagingFiles;
    private sealed class TransferOperation
    {
        internal required Guid Id;
        internal required PeerItem Item;
        internal required string Version;
        internal required string Token;
        internal required string Peer;
        internal required string Direction;
        internal required CancellationTokenSource Session;
        internal bool Controls, LocalCancelled, RemoteCancelled, Committed;
        internal TransferProgress? Last;
    }
    private readonly Dictionary<Guid, TransferOperation> transferOperations = new();
    private readonly Dictionary<(string Peer, string Token), Guid> transferTokens = new();
    private sealed record ControlSupport(bool Enabled, bool AppliedAck);
    private readonly ConditionalWeakTable<CancellationTokenSource, ControlSupport> controlSessions = new();
    private static string PayloadVersion(PeerItem item, string? digest = null) =>
        !string.IsNullOrEmpty(item.ContentHash) ? item.ContentHash :
        !string.IsNullOrEmpty(digest) ? digest : "revision:" + item.UpdatedAt.ToUniversalTime().Ticks;
    private bool ReceivePaused(PeerItem item, string? digest = null) => !item.Deleted && !item.Purged &&
        receivePauses?.IsPaused(item.Id.ToString("D"), item.Kind, PayloadVersion(item, digest)) == true;
    private bool RemoteReceivePaused(PeerItem item, WirePacket remote) => !item.Deleted && !item.Purged &&
        item.Kind is "File" or "Folder" or "Image" && remote.ReceivePauses != null &&
        (remote.ReceivePauses.Contains("*") || !string.IsNullOrEmpty(item.ContentHash) &&
         remote.ReceivePauses.Contains(TransferPausePolicy.Key(item.Id.ToString("D"), item.Kind, item.ContentHash)));
    private void SetTransferControls(CancellationTokenSource session, bool supported, bool appliedAck = false)
    { lock (transferLock) { controlSessions.Remove(session); controlSessions.Add(session, new(supported, appliedAck)); } }
    private bool SupportsTransferControls(CancellationTokenSource session)
    { lock (transferLock) return controlSessions?.TryGetValue(session, out var support) == true && support.Enabled; }
    private bool SupportsAppliedAck(CancellationTokenSource session)
    { lock (transferLock) return controlSessions?.TryGetValue(session, out var support) == true && support.AppliedAck; }
    private void ConfigureTransfer(Guid id, PeerItem item, string direction, CancellationTokenSource session,
        string? token, string? digest)
    {
        if (transferPeers == null || !transferPeers.TryGetValue(session, out var peer)) return;
        lock (transferLock)
        {
            foreach (var old in transferOperations.Values.Where(x => !activeTransfers.ContainsKey(x.Id)).Take(Math.Max(0, transferOperations.Count - 3072)).ToArray())
            { transferOperations.Remove(old.Id); transferTokens.Remove((old.Peer, old.Token)); }
            string operationToken = token ?? id.ToString("N");
            if (transferTokens.ContainsKey((peer.Id, operationToken))) throw new InvalidDataException("Reused transfer token.");
            var operation = new TransferOperation { Id = id, Item = item, Version = PayloadVersion(item, digest),
                Token = operationToken, Peer = peer.Id, Direction = direction, Session = session,
                Controls = SupportsTransferControls(session) && token != null };
            transferOperations[id] = operation;
            transferTokens[(peer.Id, operationToken)] = id;
        }
    }
    private void RememberTransferProgress(TransferProgress progress)
    { lock (transferLock) if (transferOperations?.TryGetValue(progress.TransferId, out var operation) == true) operation.Last = progress; }
    private bool TransferCancelled(Guid id)
    { lock (transferLock) return transferOperations?.TryGetValue(id, out var op) == true && (op.LocalCancelled || op.RemoteCancelled); }
    private bool CommitReceivedTransfer(Guid id, Func<bool> commit)
    {
        lock (transferLock)
        {
            if (!transferOperations.TryGetValue(id, out var op) || op.LocalCancelled || op.RemoteCancelled ||
                op.Session.IsCancellationRequested || receivePauses.IsPaused(op.Item.Id.ToString("D"), op.Item.Kind, op.Version))
                throw new OperationCanceledException("Reception stopped before import commitment.");
            bool applied = commit();
            if (applied) op.Committed = true;
            return applied;
        }
    }
    private bool PauseAndCancelOperation(Guid id)
    {
        TransferOperation? selected;
        CancellationTokenSource fallback;
        TransferOperation[] affected;
        lock (transferLock)
        {
            if (!activeTransfers.TryGetValue(id, out var active)) return false;
            fallback = active.Session;
            transferOperations.TryGetValue(id, out selected);
            if (selected?.Committed == true) return false;
            if (active.Direction == "upload") pausedUploads.Add(active.ItemId);
            if (selected != null) selected.LocalCancelled = true;
            affected = transferOperations.Values.Where(op => !op.Committed && activeTransfers.ContainsKey(op.Id) &&
                (op.Id == id || selected?.Direction == "download" && op.Direction == "download" &&
                 op.Item.Id == selected.Item.Id && op.Version == selected.Version)).ToArray();
            foreach (var op in affected) op.LocalCancelled = true;
            if (selected?.Direction == "download")
                try { receivePauses.Block(selected.Item.Id.ToString("D"), selected.Item.Kind, selected.Version); }
                catch (Exception error) when (error is IOException or UnauthorizedAccessException) { Report("Could not persist transfer pause: " + error.Message); }
            foreach (var op in affected)
                try { op.Session.Cancel(); } catch (ObjectDisposedException) { }
        }
        foreach (var operation in affected)
        {
            if (operation.Controls) _ = SendTransferCancelAsync(operation);
        }
        if (affected.Length == 0) try { fallback.Cancel(); } catch (ObjectDisposedException) { }
        return true;
    }
    private void ThrowIfReceivePaused(Guid id, PeerItem item, string? digest)
    {
        if (!ReceivePaused(item, digest)) return;
        PauseAndCancelOperation(id);
        throw new OperationCanceledException("This payload version is paused until manual retry.");
    }
    private async Task SendTransferCancelAsync(TransferOperation operation)
    {
        for (int attempt = 0; attempt < 2; attempt++)
        {
            try
            {
                string? link;
                lock (settingsLock) link = connectionLinks.FirstOrDefault(x => DeviceIdentity(x) == operation.Peer);
                if (link == null || !TryReadLink(link, out var peer)) return;
                using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(4));
                using var client = new TcpClient();
                await client.ConnectAsync(peer.Host, peer.Port, timeout.Token);
                using var stream = client.GetStream();
                var wire = await HandshakeAsync(stream, peer.Key, true, timeout.Token);
                await SendJsonAsync(stream, wire, new WirePacket { Type = "transfer-cancel", ReturnLink = ReturnPairingLink(),
                    TransferToken = operation.Token, Item = new PeerItem { Id = operation.Item.Id } }, timeout.Token);
                var ack = await ReceiveJsonAsync(stream, wire, timeout.Token);
                if (ack.Type == "transfer-cancel-ack" && ack.TransferToken == operation.Token) return;
            }
            catch (Exception error) when (error is IOException or InvalidDataException or SocketException or OperationCanceledException or ObjectDisposedException or System.Security.Cryptography.CryptographicException)
            { if (attempt == 1) Report("Cancellation notice delivery: " + error.Message); }
        }
    }
    private async Task AcceptTransferCancelAsync(WirePacket packet, Stream stream, WireSession wire, CancellationToken token)
    {
        if (!IsTrustedControlPeer(packet.ReturnLink) || packet.Item == null || !Guid.TryParse(packet.TransferToken, out _))
            throw new InvalidDataException("Unauthorized cancellation notice.");
        string peer = DeviceIdentity(packet.ReturnLink!);
        TransferOperation? operation = null;
        TransferProgress? correction = null;
        lock (transferLock)
        {
            if (transferTokens.TryGetValue((peer, packet.TransferToken!), out var id) && transferOperations.TryGetValue(id, out var found) &&
                found.Item.Id == packet.Item.Id && !found.Committed && found.Last?.Stage != "completed")
            {
                if (activeTransfers.ContainsKey(id))
                {
                    operation = found;
                    try { found.Session.Cancel(); } catch (ObjectDisposedException) { }
                }
                found.RemoteCancelled = true;
                if (found.Last?.Stage == "failed") correction = found.Last with { Stage = "cancelled" };
                if (correction != null) found.Last = correction;
            }
        }
        if (correction != null) TransferChanged?.Invoke(correction);
        await SendJsonAsync(stream, wire, new WirePacket { Type = "transfer-cancel-ack", TransferToken = packet.TransferToken }, token);
    }
}
