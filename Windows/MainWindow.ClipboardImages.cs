using System;
using System.Collections.Generic;
using System.IO;
using System.Windows.Media.Imaging;

namespace ClipVault
{
    public partial class MainWindow
    {
        private static readonly HashSet<string> ImageFileExtensions = new(StringComparer.OrdinalIgnoreCase)
        {
            ".png", ".jpg", ".jpeg", ".jfif", ".bmp", ".gif", ".tif", ".tiff", ".ico", ".webp", ".heic", ".avif"
        };

        private (bool Pictures, bool Files) SaveClipboardPaths(IEnumerable<string> paths)
        {
            bool pictures = false, files = false;
            bool capturePictures = preferences.AutoCapturePictures;
            bool captureFiles = preferences.AutoCaptureFiles;
            foreach (string path in paths)
            {
                // Disabled image capture must not reclassify copied image files as Files.
                bool imagePath = File.Exists(path) && ImageFileExtensions.Contains(Path.GetExtension(path));
                if (imagePath && !capturePictures) continue;
                if (!imagePath && !captureFiles) continue;
                var image = DecodeClipboardImageFile(path);
                if (image != null)
                {
                    if (SaveClipboardImage(image, Path.GetFileName(path)))
                    {
                        pictures = true;
                        RefreshCommittedClipboardPath(picture: true);
                    }
                }
                else if (captureFiles)
                {
                    if (SaveClipboardFileOrFolder(path))
                    {
                        files = true;
                        RefreshCommittedClipboardPath(picture: false);
                    }
                }
            }
            return (pictures, files);
        }

        private void RefreshCommittedClipboardPath(bool picture)
        {
            // Each save has closed its snapshot and committed its row before
            // refreshing; later files in the drop list can still be copying.
            _ = Dispatcher.InvokeAsync(() =>
            {
                if (picture ? currentTab == HistoryTab.Pictures : currentTab == HistoryTab.Files)
                    LoadClipboardHistory();
                else
                    _ = RefreshTabCountsAsync();
            });
        }

        private static BitmapSource? DecodeClipboardImageFile(string path)
        {
            if (!ImageFileExtensions.Contains(Path.GetExtension(path)) || !File.Exists(path)) return null;
            try
            {
                using var stream = File.OpenRead(path);
                if (stream.Length > MaxFileBytes) return null;
                var decoder = BitmapDecoder.Create(stream, BitmapCreateOptions.PreservePixelFormat, BitmapCacheOption.OnDemand);
                var frame = decoder.Frames[0];
                if ((long)frame.PixelWidth * frame.PixelHeight > 100_000_000) return null;
                // Materialize the pixels before closing the original file.
                var copy = new WriteableBitmap(frame);
                copy.Freeze();
                return copy;
            }
            catch (Exception error) when (error is IOException or NotSupportedException or
                FileFormatException or ArgumentException or InvalidOperationException or System.Runtime.InteropServices.COMException)
            {
                return null;
            }
        }
    }
}
