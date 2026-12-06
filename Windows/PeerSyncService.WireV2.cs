using System;
using System.Buffers.Binary;
using System.IO;
using System.Linq;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Threading.Tasks;

namespace ClipVault;
internal sealed partial class PeerSyncService
{
    // Pairing secrets remain persistent capabilities; per-connection derived keys
    // and AAD bind every frame to both fresh challenges, direction, order and item.
    private sealed class WireSession
    {
        internal readonly byte[] SendKey, ReceiveKey, ClientNonce, ServerNonce;
        internal readonly byte SendDirection, ReceiveDirection;
        internal ulong SendSequence, ReceiveSequence;
        internal WireSession(byte[] key, byte[] clientNonce, byte[] serverNonce, bool client)
        {
            ClientNonce = (byte[])clientNonce.Clone(); ServerNonce = (byte[])serverNonce.Clone();
            byte[] master = HMACSHA256.HashData(key, Encoding.ASCII.GetBytes("ClipVault-Wire-v2\0").Concat(clientNonce).Concat(serverNonce).ToArray());
            byte[] forward = HMACSHA256.HashData(master, Encoding.ASCII.GetBytes("client-to-server"));
            byte[] reverse = HMACSHA256.HashData(master, Encoding.ASCII.GetBytes("server-to-client"));
            SendKey = client ? forward : reverse; ReceiveKey = client ? reverse : forward;
            SendDirection = client ? (byte)0 : (byte)1; ReceiveDirection = client ? (byte)1 : (byte)0;
            CryptographicOperations.ZeroMemory(master);
        }
        internal byte[] Aad(bool send, string context)
        {
            byte[] aad = new byte[77 + Encoding.UTF8.GetByteCount(context)];
            "CVP2"u8.CopyTo(aad); ClientNonce.CopyTo(aad, 4); ServerNonce.CopyTo(aad,36);
            aad[68] = send ? SendDirection : ReceiveDirection;
            BinaryPrimitives.WriteUInt64BigEndian(aad.AsSpan(69,8), send ? SendSequence : ReceiveSequence);
            Encoding.UTF8.GetBytes(context, aad.AsSpan(77)); return aad;
        }
    }
    private static async Task<WireSession> HandshakeAsync(Stream stream, byte[] key, bool client, CancellationToken token)
    {
        using var deadline = CancellationTokenSource.CreateLinkedTokenSource(token);
        deadline.CancelAfter(TimeSpan.FromSeconds(client ? 10 : 5));
        token = deadline.Token;
        byte[] own = RandomNumberGenerator.GetBytes(32), remote = new byte[32];
        async Task WriteHello() { await stream.WriteAsync("CVP2"u8.ToArray(), token); await stream.WriteAsync(own,token); }
        async Task ReadHello()
        {
            byte[] magic=new byte[4];
            try { await stream.ReadExactlyAsync(magic,token); }
            catch (EndOfStreamException e) { throw new InvalidDataException("Protocol 2 is required. Update ClipVault on both devices.", e); }
            if (!magic.AsSpan().SequenceEqual("CVP2"u8)) throw new InvalidDataException("Protocol 2 is required. Update ClipVault on both devices.");
            await stream.ReadExactlyAsync(remote, token);
        }
        if (client) { await WriteHello(); await ReadHello(); } else { await ReadHello(); await WriteHello(); }
        return new WireSession(key,client?own:remote,client?remote:own,client);
    }
    private static async Task<string> PayloadDigestAsync(string path, CancellationToken token)
    {
        await using var file = File.OpenRead(path);
        return Convert.ToHexString(await SHA256.HashDataAsync(file, token));
    }
    private static string ChunkContext(Guid id,long offset) => id.ToString("D").ToLowerInvariant() + ":" + offset.ToString(System.Globalization.CultureInfo.InvariantCulture);
}
