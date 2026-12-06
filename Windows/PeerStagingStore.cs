using System;
using System.IO;
using System.Text.RegularExpressions;

namespace ClipVault;

// Each running service owns an exclusive lease; startup only reclaims dead leases.
internal sealed class PeerStagingStore : IDisposable
{
    internal string SessionDirectory { get; }
    private readonly FileStream lease;
    internal PeerStagingStore(string root)
    {
        root = Path.GetFullPath(root);
        Directory.CreateDirectory(root);
        CleanupLegacyTemp();
        foreach (var candidate in Directory.EnumerateDirectories(root, "session-*"))
        {
            try
            {
                if ((File.GetAttributes(candidate) & FileAttributes.ReparsePoint) != 0) continue;
                if (!Path.GetFullPath(candidate).StartsWith(root + Path.DirectorySeparatorChar, StringComparison.OrdinalIgnoreCase)) continue;
                using (var probe = new FileStream(Path.Combine(candidate, ".lease"), FileMode.Open, FileAccess.ReadWrite, FileShare.None))
                {
                    foreach (var file in Directory.EnumerateFiles(candidate))
                        if (Path.GetFileName(file) != ".lease") File.Delete(file);
                }
                Directory.Delete(candidate, true);
            }
            catch (IOException) { } // A live process (or still-open payload) retains ownership.
            catch (UnauthorizedAccessException) { }
        }
        SessionDirectory = Path.Combine(root, "session-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(SessionDirectory);
        lease = new FileStream(Path.Combine(SessionDirectory, ".lease"), FileMode.CreateNew, FileAccess.ReadWrite, FileShare.None);
    }
    internal string CreatePath() => Path.Combine(SessionDirectory, Guid.NewGuid().ToString("N") + ".bin");
    private static void CleanupLegacyTemp()
    {
        try
        {
            foreach (var name in Directory.EnumerateFiles(Path.GetTempPath(), "cv-p2p-*"))
            {
                try
                {
                    var file = new FileInfo(name);
                    if (!Regex.IsMatch(file.Name, @"\Acv-p2p-(?:recv-[0-9a-f]{32}|[0-9a-f]{32}\.zip)\z") ||
                        (file.Attributes & FileAttributes.ReparsePoint) != 0 || file.LastWriteTimeUtc > DateTime.UtcNow.AddDays(-1)) continue;
                    using (new FileStream(name, FileMode.Open, FileAccess.ReadWrite, FileShare.None)) { }
                    File.Delete(name);
                }
                catch (IOException) { }
                catch (UnauthorizedAccessException) { }
            }
        }
        catch (IOException) { }
        catch (UnauthorizedAccessException) { }
    }
    public void Dispose() => lease.Dispose();
}
