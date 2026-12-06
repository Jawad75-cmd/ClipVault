using System;
using System.IO;
using System.Linq;
using System.Security.Cryptography;
using System.Text;

namespace ClipVault
{
    public partial class MainWindow
    {
        private static string CopySnapshotAndFingerprint(string source, string destination, bool folder)
        {
            // Reuse one bounded buffer across all files, including multi-GB items.
            byte[] buffer = new byte[1024 * 1024];
            long total = 0;

            byte[] CopyFile(string from, string to)
            {
                if ((File.GetAttributes(from) & FileAttributes.ReparsePoint) != 0)
                    throw new IOException("File links are not supported.");
                // Deny new writers/deletion while copying. The digest describes
                // this private copy, never a source metadata approximation.
                using var input = new FileStream(from, FileMode.Open, FileAccess.Read,
                    FileShare.Read, buffer.Length, FileOptions.SequentialScan);
                if (input.Length > MaxFileBytes - total)
                    throw new IOException("Copied snapshot exceeds 5 GB.");
                using var output = new FileStream(to, FileMode.CreateNew, FileAccess.Write,
                    FileShare.None, buffer.Length, FileOptions.SequentialScan);
                using var hash = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
                int count;
                while ((count = input.Read(buffer, 0, buffer.Length)) != 0)
                {
                    if (count > MaxFileBytes - total)
                        throw new IOException("Copied snapshot exceeds 5 GB.");
                    output.Write(buffer, 0, count);
                    hash.AppendData(buffer, 0, count);
                    total += count;
                }
                // FileStream disposal closes the complete payload before the
                // caller can insert a history row or emit a committed change.
                return hash.GetHashAndReset();
            }

            if (!folder) return Convert.ToHexString(CopyFile(source, destination));

            using var treeHash = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
            void Visit(string from, string to)
            {
                if ((File.GetAttributes(from) & FileAttributes.ReparsePoint) != 0)
                    throw new IOException("Folder links are not supported.");
                Directory.CreateDirectory(to);
                // Keep SnapshotContentFingerprint's exact D/F format and ordinal
                // traversal, including empty directories and Unicode names.
                treeHash.AppendData(Encoding.UTF8.GetBytes("D\0" +
                    Path.GetRelativePath(source, from).Replace('\\', '/') + "\0"));
                foreach (string file in Directory.EnumerateFiles(from).OrderBy(value => value, StringComparer.Ordinal))
                {
                    treeHash.AppendData(Encoding.UTF8.GetBytes("F\0" +
                        Path.GetRelativePath(source, file).Replace('\\', '/') + "\0"));
                    treeHash.AppendData(CopyFile(file, Path.Combine(to, Path.GetFileName(file))));
                }
                foreach (string child in Directory.EnumerateDirectories(from).OrderBy(value => value, StringComparer.Ordinal))
                    Visit(child, Path.Combine(to, Path.GetFileName(child)));
            }
            Visit(source, destination);
            return Convert.ToHexString(treeHash.GetHashAndReset());
        }
    }
}
