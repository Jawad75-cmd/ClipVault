using System;
using System.IO;
using System.Linq;
using System.Security.Cryptography;
using System.Text;
using Microsoft.Data.Sqlite;

namespace ClipVault
{
    public partial class MainWindow
    {
        private static string SnapshotContentFingerprint(string path, bool folder)
        {
            if ((File.GetAttributes(path) & FileAttributes.ReparsePoint) != 0)
                throw new IOException("Snapshot links are not supported.");
            if (!folder)
            {
                using var input = File.OpenRead(path);
                return Convert.ToHexString(SHA256.HashData(input));
            }
            using var hash = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
            void Visit(string directory)
            {
                if ((File.GetAttributes(directory) & FileAttributes.ReparsePoint) != 0)
                    throw new IOException("Folder links are not supported.");
                // Include names and directory entries, even when they contain no files.
                hash.AppendData(Encoding.UTF8.GetBytes("D\0" + Path.GetRelativePath(path, directory).Replace('\\', '/') + "\0"));
                foreach (string file in Directory.EnumerateFiles(directory).OrderBy(value => value, StringComparer.Ordinal))
                {
                    if ((File.GetAttributes(file) & FileAttributes.ReparsePoint) != 0)
                        throw new IOException("File links are not supported.");
                    hash.AppendData(Encoding.UTF8.GetBytes("F\0" + Path.GetRelativePath(path, file).Replace('\\', '/') + "\0"));
                    using var input = File.OpenRead(file);
                    hash.AppendData(SHA256.HashData(input));
                }
                foreach (string child in Directory.EnumerateDirectories(directory).OrderBy(value => value, StringComparer.Ordinal)) Visit(child);
            }
            Visit(path);
            return Convert.ToHexString(hash.GetHashAndReset());
        }

        private static string SnapshotIdentity(string type, string canonicalPath, string contentFingerprint) =>
            Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(
                "snapshot-v1\n" + type + "\n" + canonicalPath.ToUpperInvariant() + "\n" + contentFingerprint)));

        private bool HasSavedSnapshot(SqliteConnection connection, string type, string fingerprint,
            string legacyFingerprint, string contentFingerprint)
        {
            using var query = connection.CreateCommand();
            query.CommandText = "SELECT ContentHash,ImageFile,Content FROM ClipboardHistory WHERE ItemType=$type AND ContentHash IN ($hash,$legacy);";
            query.Parameters.AddWithValue("$type", type);
            query.Parameters.AddWithValue("$hash", fingerprint);
            query.Parameters.AddWithValue("$legacy", legacyFingerprint);
            using var rows = query.ExecuteReader();
            while (rows.Read())
            {
                if (rows.IsDBNull(1)) continue;
                string payload = Path.Combine(FileStorePath(rows.GetString(1)), SafeItemName(rows.GetString(2)));
                bool present = type == "Folder" ? Directory.Exists(payload) : File.Exists(payload);
                if (!present) continue;
                if (rows.GetString(0) == fingerprint) return true;
                // Old releases hashed the source path only. Compare their saved
                // bytes without changing their ID, timestamp or peer metadata.
                try { if (SnapshotContentFingerprint(payload, type == "Folder") == contentFingerprint) return true; }
                catch (IOException) { }
                catch (UnauthorizedAccessException) { }
            }
            return false;
        }
    }
}
