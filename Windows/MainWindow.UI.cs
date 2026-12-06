using System;
using System.IO;
using System.Linq;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Animation;
using Microsoft.Data.Sqlite;

namespace ClipVault
{
    public partial class MainWindow
    {
        private static System.Windows.Media.Geometry? MakeArc(double startDeg, double sweepDeg)
        {
            if (sweepDeg <= 0.001) return null;
            sweepDeg = Math.Min(359.999, sweepDeg);
            const double radius = 70;
            static Point Spot(double degrees)
            {
                double angle = degrees * Math.PI / 180.0;
                return new Point(83 + 70 * Math.Cos(angle), 83 + 70 * Math.Sin(angle));
            }
            var figure = new PathFigure { StartPoint = Spot(startDeg), IsClosed = false };
            figure.Segments.Add(new ArcSegment(Spot(startDeg + sweepDeg),
                new Size(radius, radius), 0, sweepDeg >= 180,
                SweepDirection.Clockwise, true));
            var shape = new PathGeometry();
            shape.Figures.Add(figure);
            shape.Freeze();
            return shape;
        }

        private void UpdateStorageChart(long databaseBytes, long imageBytes, long fileBytes)
        {
            long textBytes = 0;
            try
            {
                using var connection = Connect();
                using var command = connection.CreateCommand();
                command.CommandText = @"SELECT COALESCE(SUM(LENGTH(CAST(Content AS BLOB))),0)
                    FROM ClipboardHistory WHERE ItemType='Text';";
                textBytes = Math.Max(0, Convert.ToInt64(command.ExecuteScalar()));
            }
            catch { /* Remaining usage still renders. */ }
            long overhead = Math.Max(0, databaseBytes - textBytes);
            long total = Math.Max(0, textBytes + overhead + imageBytes + fileBytes);
            StorageTotalText.Text = FormatBytes(total);
            StorageTotalLabel.Text = T("Stored locally", "محفوظ محليًا");

            var entries = new (long Bytes, System.Windows.Shapes.Path Arc, TextBlock Legend,
                string Label, string Arabic)[]
            {
                (textBytes, StorageTextArc, StorageTextLegend, "Text", "النصوص"),
                (imageBytes, StorageImagesArc, StorageImagesLegend, "Pictures", "الصور"),
                (fileBytes, StorageFilesArc, StorageFilesLegend, "Files", "الملفات"),
                (overhead, StorageDbArc, StorageDbLegend, "Database", "قاعدة البيانات")
            };
            double angle = -90;
            foreach (var (bytes, arc, legend, en, ar) in entries)
            {
                double portion = total == 0 ? 0 : (double)bytes / total;
                double sweep = portion * 360;
                arc.Data = MakeArc(angle, sweep);
                legend.Text = $"{T(en, ar)} · {FormatBytes(bytes)}";
                angle += sweep;
            }
        }
    }
}
