using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text.Json;

namespace ClipVault;

// A receive pause belongs to a payload version, never to its source peer or list rank.
internal sealed class TransferPausePolicy
{
    private readonly string path;
    private readonly object gate = new();
    private readonly HashSet<string> keys = new(StringComparer.Ordinal);
    private bool unreadable;
    internal TransferPausePolicy(string path)
    {
        this.path = path;
        try
        {
            if (!File.Exists(path)) return;
            if (new FileInfo(path).Length > 16 * 1024 * 1024) throw new IOException("Pause store too large.");
            foreach (var key in JsonSerializer.Deserialize<string[]>(File.ReadAllText(path)) ?? throw new IOException("Invalid pause store."))
            {
                var parts = key.Split('|');
                if (parts.Length != 3 || !Guid.TryParse(parts[0], out _) ||
                    parts[1] is not ("file" or "folder" or "image") || parts[2].Length is < 1 or > 512)
                    throw new IOException("Invalid pause record.");
                keys.Add(key);
            }
        }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException or JsonException)
        { unreadable = true; }
    }
    internal static string Key(string id, string kind, string version) =>
        Guid.Parse(id).ToString("D") + "|" + kind.ToLowerInvariant() + "|" + version.ToLowerInvariant();
    internal bool IsPaused(string id, string kind, string version)
    {
        if (kind is not ("File" or "Folder" or "Image")) return false;
        lock (gate) return unreadable || keys.Contains(Key(id, kind, version));
    }
    internal void Block(string id, string kind, string version)
    {
        if (kind is not ("File" or "Folder" or "Image")) return;
        lock (gate) { keys.Add(Key(id, kind, version)); Persist(); }
    }
    internal string[] ManifestKeys()
    { lock (gate) return unreadable ? new[] { "*" } : keys.Take(2048).ToArray(); }
    internal void Clear()
    { lock (gate) { keys.Clear(); Persist(); unreadable = false; } }
    private void Persist()
    {
        Directory.CreateDirectory(Path.GetDirectoryName(path)!);
        string temp = path + ".tmp-" + Guid.NewGuid().ToString("N");
        try { File.WriteAllText(temp, JsonSerializer.Serialize(keys)); File.Move(temp, path, true); }
        catch { unreadable = true; throw; }
        finally { try { File.Delete(temp); } catch { } }
    }
}
