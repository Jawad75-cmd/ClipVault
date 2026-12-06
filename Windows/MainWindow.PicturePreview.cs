using System;
using System.Windows;
using System.Windows.Input;
using System.Windows.Media.Imaging;

namespace ClipVault
{
    public partial class MainWindow
    {
        private Point pictureDragPoint;
        private Vector pictureDragOffset;

        private void ResetPictureZoom()
        {
            PictureZoom.ScaleX = PictureZoom.ScaleY = 1;
            PictureOffset.X = PictureOffset.Y = 0;
            ZoomResetButton.Content = "100%";
            PictureViewport.Cursor = Cursors.Arrow;
        }

        private void ChangePictureZoom(double factor, Point anchor)
        {
            if (PreviewImage.Source == null) return;
            double current = PictureZoom.ScaleX;
            double next = Math.Clamp(current * factor, 1, 8);
            var center = new Point(PictureViewport.ActualWidth / 2, PictureViewport.ActualHeight / 2);
            Vector fromCenter = anchor - center;
            double ratio = next / current;
            PictureOffset.X = fromCenter.X - (fromCenter.X - PictureOffset.X) * ratio;
            PictureOffset.Y = fromCenter.Y - (fromCenter.Y - PictureOffset.Y) * ratio;
            PictureZoom.ScaleX = PictureZoom.ScaleY = next;
            ClampPictureOffset();
            ZoomResetButton.Content = $"{next * 100:0}%";
        }

        private void ClampPictureOffset()
        {
            if (PreviewImage.Source is not BitmapSource source || source.PixelWidth == 0 || source.PixelHeight == 0)
                return;
            double width = PictureViewport.ActualWidth, height = PictureViewport.ActualHeight;
            double fit = Math.Min(width / source.Width, height / source.Height) * PictureZoom.ScaleX;
            double maxX = Math.Max(0, (source.Width * fit - width) / 2);
            double maxY = Math.Max(0, (source.Height * fit - height) / 2);
            PictureOffset.X = Math.Clamp(PictureOffset.X, -maxX, maxX);
            PictureOffset.Y = Math.Clamp(PictureOffset.Y, -maxY, maxY);
            PictureViewport.Cursor = PictureZoom.ScaleX > 1 ? Cursors.SizeAll : Cursors.Arrow;
        }

        private Point PictureCenter() => new(PictureViewport.ActualWidth / 2, PictureViewport.ActualHeight / 2);
        private void ZoomIn_Click(object sender, RoutedEventArgs e) => ChangePictureZoom(1.25, PictureCenter());
        private void ZoomOut_Click(object sender, RoutedEventArgs e) => ChangePictureZoom(1 / 1.25, PictureCenter());
        private void ZoomReset_Click(object sender, RoutedEventArgs e) { ResetPictureZoom(); ClampPictureOffset(); }
        private void PictureViewport_SizeChanged(object sender, SizeChangedEventArgs e) => ClampPictureOffset();
        private void PictureViewport_Wheel(object sender, MouseWheelEventArgs e)
        {
            ChangePictureZoom(Math.Pow(1.25, e.Delta / 120.0), e.GetPosition(PictureViewport));
            e.Handled = true;
        }
        private void PictureViewport_Down(object sender, MouseButtonEventArgs e)
        {
            if (PictureZoom.ScaleX <= 1 || PreviewImage.Source == null) return;
            pictureDragPoint = e.GetPosition(PictureViewport);
            pictureDragOffset = new Vector(PictureOffset.X, PictureOffset.Y);
            PictureViewport.CaptureMouse();
            e.Handled = true;
        }
        private void PictureViewport_Move(object sender, MouseEventArgs e)
        {
            if (!PictureViewport.IsMouseCaptured) return;
            if (e.LeftButton != MouseButtonState.Pressed) { EndPictureDrag(); return; }
            Vector movement = e.GetPosition(PictureViewport) - pictureDragPoint;
            PictureOffset.X = pictureDragOffset.X + movement.X;
            PictureOffset.Y = pictureDragOffset.Y + movement.Y;
            ClampPictureOffset();
        }
        private void PictureViewport_Up(object sender, MouseButtonEventArgs e)
        {
            if (!PictureViewport.IsMouseCaptured) return;
            EndPictureDrag();
            e.Handled = true;
        }
        private void EndPictureDrag()
        {
            if (PictureViewport.IsMouseCaptured) PictureViewport.ReleaseMouseCapture();
        }
    }
}
