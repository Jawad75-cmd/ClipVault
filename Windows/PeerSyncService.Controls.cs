using System;
using System.Collections.Generic;
using System.Linq;
using System.Globalization;
using System.Threading;
using System.Threading.Tasks;

namespace ClipVault
{
    internal sealed partial class PeerSyncService
    {
        internal sealed record ContentSetting(bool Enabled, long Revision, string Author, string? UpdatedAtUtc = null);
        private sealed record SyncScopeSetting(bool? Enabled, string? UpdatedAtUtc, string? DeviceId);

        private static readonly string[] ContentKinds = { "Text", "Pictures", "Files" };
        private static string ScopeKind(string kind) => kind switch { "Pictures" => "Image", "Files" => "File", _ => kind };
        private readonly Dictionary<string, ContentSetting> contentSettings = new(StringComparer.Ordinal);
        private readonly SemaphoreSlim controlGate = new(1, 1);
        private readonly Dictionary<string, DateTime> eraseTargets = new(StringComparer.Ordinal);
        private DateTime erasedThrough = DateTime.UnixEpoch;
        internal Func<IReadOnlyDictionary<string, ContentSetting>, DateTime, Task>? ApplyRemoteControls { get; set; }
        internal event Action? PairingSucceeded;

        internal IReadOnlyDictionary<string, ContentSetting> SavedContentSettings
        {
            get { lock (settingsLock) return new Dictionary<string, ContentSetting>(contentSettings); }
        }

        internal void SetContentSetting(string kind, bool enabled)
        {
            lock (settingsLock)
            {
                if (!ContentKinds.Contains(kind)) throw new ArgumentException("Unknown content setting.", nameof(kind));
                var previous = contentSettings.GetValueOrDefault(kind);
                contentSettings[kind] = new ContentSetting(enabled, checked((previous?.Revision ?? 0) + 1),
                    meshDeviceId, NextScopeTime(previous));
                Save();
            }
        }

        internal void PublishErase(DateTime cutoff, IEnumerable<string>? targets = null)
        {
            lock (settingsLock)
            {
                if (cutoff > erasedThrough) erasedThrough = cutoff;
                if (targets != null)
                    foreach (string target in targets)
                        if (cutoff > eraseTargets.GetValueOrDefault(target))
                            eraseTargets[target] = cutoff;
            }
        }

        private WirePacket CreateManifestForPeer(List<PeerItem> own, string? link)
        {
            lock (settingsLock)
            {
                var packet = CreateManifest(own);
                if (link != null && IsTrustedControlPeer(link) &&
                    eraseTargets.TryGetValue(DeviceIdentity(link), out var cutoff))
                    packet.ErasedThrough = cutoff;
                return packet;
            }
        }

        private bool IsAfterErase(PeerItem item)
        {
            lock (settingsLock) return item.Purged || item.UpdatedAt > erasedThrough;
        }

        private bool IsTrustedControlPeer(string? link)
        {
            if (link == null || !TryReadLink(link, out var sender)) return false;
            lock (settingsLock)
            {
                string identity = DeviceIdentity(link);
                return !meshRevoked.Contains(identity) && !meshRetired.Contains(Fingerprint(sender.Key)) &&
                    connectionLinks.Any(saved => DeviceIdentity(saved) == identity && TryReadLink(saved, out var peer) &&
                        System.Security.Cryptography.CryptographicOperations.FixedTimeEquals(sender.Key, peer.Key));
            }
        }

        private static bool TryScopeTime(string? value, out DateTimeOffset time)
        {
            time = default;
            if (value is not { Length: >= 20 and <= 30 } || value[^1] != 'Z') return false;
            if (value.Length > 20 && (value[19] != '.' ||
                value[20..^1].Any(character => character is < '0' or > '9'))) return false;
            string ticks = value.Length > 28 ? value[..27] + "Z" : value;
            return DateTimeOffset.TryParseExact(ticks, "yyyy-MM-dd'T'HH:mm:ss.FFFFFFF'Z'",
                CultureInfo.InvariantCulture, DateTimeStyles.AssumeUniversal, out time);
        }

        private static string NextScopeTime(ContentSetting? previous)
        {
            var now = DateTimeOffset.UtcNow;
            if (TryScopeTime(previous?.UpdatedAtUtc, out var prior) && prior >= now)
                now = prior.AddTicks(1);
            return now.UtcDateTime.ToString("O");
        }

        private Dictionary<string, SyncScopeSetting>? CreateSyncScope()
        {
            var scope = contentSettings.Where(pair => pair.Value.UpdatedAtUtc != null)
                .ToDictionary(pair => ScopeKind(pair.Key), pair => new SyncScopeSetting(
                    pair.Value.Enabled, pair.Value.UpdatedAtUtc, pair.Value.Author), StringComparer.Ordinal);
            return scope.Count == 0 ? null : scope;
        }

        private ContentSetting? ReadIncomingSetting(WirePacket packet, string kind, ContentSetting? existing)
        {
            long revision = existing?.Revision ?? 0;
            ContentSetting? windows = packet.ContentSettings?.GetValueOrDefault(kind);
            bool validWindows = windows is { Revision: > 0 and < long.MaxValue } && IsFingerprint(windows.Author)
                && !meshRevoked.Contains(windows.Author);
            if (packet.SyncScope?.GetValueOrDefault(ScopeKind(kind)) is { } scope)
            {
                if (scope.Enabled is not bool enabled || !IsFingerprint(scope.DeviceId) ||
                    meshRevoked.Contains(scope.DeviceId!) || !TryScopeTime(scope.UpdatedAtUtc, out var time) ||
                    time <= DateTimeOffset.UnixEpoch || time > DateTimeOffset.UtcNow.AddMinutes(5)) return null;

                if (TryScopeTime(existing?.UpdatedAtUtc, out var previousTime))
                {
                    int comparison = time.CompareTo(previousTime);
                    if (comparison == 0)
                    {
                        // Android timestamps may include nanoseconds beyond .NET's tick precision.
                        comparison = ScopeFraction(scope.UpdatedAtUtc!).CompareTo(ScopeFraction(existing!.UpdatedAtUtc!));
                        if (comparison == 0) comparison = string.CompareOrdinal(scope.DeviceId, existing.Author);
                    }
                    if (comparison <= 0) return null;
                }
                if (revision >= long.MaxValue - 1) return null;
                long next = validWindows ? Math.Max(windows!.Revision, revision + 1) : revision + 1;
                return new ContentSetting(enabled, next, scope.DeviceId!, scope.UpdatedAtUtc);
            }
            if (!validWindows || windows!.Revision < revision ||
                (windows.Revision == revision && string.CompareOrdinal(windows.Author, existing?.Author) <= 0))
                return null;
            return windows with { UpdatedAtUtc = NextScopeTime(existing) };
        }

        private static int ScopeFraction(string timestamp)
        {
            int dot = timestamp.IndexOf('.');
            if (dot < 0) return 0;
            int result = 0;
            for (int index = dot + 1; index <= dot + 9; index++)
                result = result * 10 + (index < timestamp.Length && timestamp[index] is >= '0' and <= '9'
                    ? timestamp[index] - '0' : 0);
            return result;
        }

        private async Task AcceptControlsAsync(WirePacket packet, bool trusted, CancellationToken token)
        {
            if (!trusted || ApplyRemoteControls == null ||
                (packet.ContentSettings == null && packet.SyncScope == null && packet.ErasedThrough == null)) return;

            await controlGate.WaitAsync(token);
            try
            {
                var changes = new Dictionary<string, ContentSetting>(StringComparer.Ordinal);
                DateTime erase = DateTime.UnixEpoch;
                lock (settingsLock)
                {
                    foreach (string kind in ContentKinds)
                    {
                        var incoming = ReadIncomingSetting(packet, kind, contentSettings.GetValueOrDefault(kind));
                        if (incoming == null) continue;
                        changes[kind] = incoming;
                        contentSettings[kind] = incoming;
                    }
                    if (changes.Count > 0) Save();
                    if (packet.ErasedThrough is DateTime cutoff && cutoff.Kind == DateTimeKind.Utc &&
                        cutoff > erasedThrough && cutoff <= DateTime.UtcNow.AddMinutes(5))
                        erase = cutoff;
                }
                if (changes.Count == 0 && erase == DateTime.UnixEpoch) return;
                await ApplyRemoteControls(changes, erase);
                PublishErase(erase);
            }
            finally { controlGate.Release(); }
        }
    }
}
