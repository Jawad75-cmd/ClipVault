using System;
using System.Collections.Generic;
using System.Linq;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Documents;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using System.Diagnostics;

namespace ClipVault
{
    public partial class MainWindow
    {
        private bool dragLayoutActive, historyRefreshAfterDrag, reorderCommitted;
        private ClipboardEntry? reorderSource, reorderDestination;
        private ClipboardEntry[]? reorderOriginalOrder;
        private bool reorderAfter, reorderPointerValid;
        private readonly Dictionary<ListBoxItem, (Transform Original, TranslateTransform Motion, long Id)> reorderMotions = new();
        private bool reorderClockRunning;
        private long reorderLastSlotUpdate;
        private static readonly DependencyProperty ReorderScrollClockProperty=DependencyProperty.Register(
            "ReorderScrollClock",typeof(double),typeof(MainWindow),new PropertyMetadata(0d,OnReorderScrollClock));
        private long reorderLastTick;
        private double reorderWheelRemaining;

        private void DragHandle_MouseDown(object sender, MouseButtonEventArgs e)
        {
            if (currentTab == HistoryTab.Trash || mousePanViewer != null) return;
            draggedContainer = ItemsControl.ContainerFromElement(HistoryList, sender as DependencyObject) as ListBoxItem;
            dragEntry = (sender as FrameworkElement)?.DataContext as ClipboardEntry;
            dragStartPoint = e.GetPosition(HistoryList); e.Handled = true;
        }
        private async void DragHandle_MouseMove(object sender, MouseEventArgs e)
        {
            if (e.LeftButton != MouseButtonState.Pressed) { dragEntry = null; return; }
            if (dragEntry == null || draggedContainer == null || dragLayoutActive) return;
            Point now = e.GetPosition(HistoryList);
            if (Math.Abs(now.X - dragStartPoint.X) < SystemParameters.MinimumHorizontalDragDistance &&
                Math.Abs(now.Y - dragStartPoint.Y) < SystemParameters.MinimumVerticalDragDistance) return;
            var item = dragEntry; dragEntry = null;
            var image = SnapshotItem(draggedContainer);
            dragAdornerLayer = AdornerLayer.GetAdornerLayer(HistoryList);
            if (dragAdornerLayer == null) return;
            StopMousePan(); StopSmoothScroll(); CancelSweepSelection();
            suppressPasteThisMouseUp = true;
            dragLayoutActive = true; reorderSource = item; reorderCommitted = false;
            reorderOriginalOrder = visibleEntries.ToArray();
            dragPreview = new DragPreviewAdorner(HistoryList, image, draggedContainer.ActualWidth, draggedContainer.ActualHeight);
            dragAdornerLayer.Add(dragPreview); dragPreview.Update(now, true);
            item.IsReorderPlaceholder = true;
            historyScrollViewer ??= FindScrollViewer(HistoryList);
            reorderLastTick = Stopwatch.GetTimestamp();
            reorderLastSlotUpdate=0; reorderClockRunning=true;
            BeginAnimation(ReorderScrollClockProperty,new DoubleAnimation(0,1,TimeSpan.FromMinutes(30)));
            StartReorderWheelCapture();
            try
            {
                DragDrop.DoDragDrop((DependencyObject)sender, new DataObject(typeof(ClipboardEntry), item), DragDropEffects.Move);
            }
            finally
            {
                StopReorderClock(); StopReorderWheelCapture(); reorderWheelRemaining = 0;
                Rect from = dragPreview?.Bounds ?? new Rect(now, draggedContainer?.RenderSize ?? new Size(1, 1));
                var positions = CardPositions();
                RemoveDragPreview();
                if (!reorderCommitted && reorderOriginalOrder != null) RestoreReorderOrder(reorderOriginalOrder);
                HistoryList.UpdateLayout();
                if (HistoryList.ItemContainerGenerator.ContainerFromItem(item) is ListBoxItem target)
                {
                    foreach (var neighbor in RealizedReorderRows(HistoryList))
                    {
                        if (neighbor.DataContext is not ClipboardEntry adjacent || adjacent.Id == item.Id ||
                            !positions.TryGetValue(adjacent.Id, out var old)) continue;
                        double distance = old.Y - neighbor.TranslatePoint(new Point(), HistoryList).Y;
                        if (Math.Abs(distance) > .5) AnimateReorderMotion(neighbor, adjacent.Id, distance, 260);
                    }
                    // Land the real container using translation only. A second bitmap
                    // adorner creates a different visual surface at drop/reveal time.
                    // Keeping the real row eliminates the size-changing handoff.
                    item.IsReorderPlaceholder = false;
                    AnimateReorderMotion(target, item.Id,
                        from.Y - target.TranslatePoint(new Point(), HistoryList).Y, 260);
                    await System.Threading.Tasks.Task.Delay(260);
                    ClearReorderMotions();
                }
                item.IsReorderPlaceholder = false;
                draggedContainer = null; reorderSource = null; reorderDestination = null; reorderOriginalOrder = null;
                dragLayoutActive = false;
                _ = Dispatcher.BeginInvoke(new Action(() => suppressPasteThisMouseUp = false), DispatcherPriority.Background);
                if (historyRefreshAfterDrag) { historyRefreshAfterDrag = false; LoadClipboardHistory(); }
            }
        }
        private static ImageSource SnapshotItem(FrameworkElement element)
        {
            // Paint in local coordinates. Rendering a positioned ListBoxItem directly
            // can capture its parent offset/transform and leave the bitmap empty.
            var size = new Size(Math.Max(1, element.ActualWidth), Math.Max(1, element.ActualHeight));
            var drawing = new DrawingVisual();
            using (var dc = drawing.RenderOpen())
                dc.DrawRectangle(new VisualBrush(element) { Stretch = Stretch.Fill }, null, new Rect(size));
            var bitmap = new RenderTargetBitmap((int)Math.Ceiling(size.Width), (int)Math.Ceiling(size.Height), 96, 96, PixelFormats.Pbgra32);
            bitmap.Render(drawing); bitmap.Freeze(); return bitmap;
        }

        private static bool CanReorder(ClipboardEntry source, ClipboardEntry destination) =>
            source.Id != destination.Id && source.IsPinned == destination.IsPinned &&
            source.IsPicture == destination.IsPicture && source.IsFile == destination.IsFile;

        private void HistoryList_DragOver(object sender, DragEventArgs e)
        {
            bool valid = dragLayoutActive && reorderSource != null && currentTab != HistoryTab.Trash &&
                e.Data.GetData(typeof(ClipboardEntry)) is ClipboardEntry source && source.Id == reorderSource.Id;
            // The WPF clock handles hover/scroll together once per render frame.
            if(valid)dragPreview?.Update(e.GetPosition(HistoryList),true);
            e.Effects = valid && reorderPointerValid ? DragDropEffects.Move : DragDropEffects.None; e.Handled = true;
        }

        private void RefreshReorderTarget(Point pointer)
        {
            reorderPointerValid = false;
            if (!dragLayoutActive || reorderSource == null) return;
            if (pointer.X < 0 || pointer.X > HistoryList.ActualWidth || pointer.Y < 0 || pointer.Y > HistoryList.ActualHeight)
            { dragPreview?.Update(pointer, false); return; }
            var rows = RealizedReorderRows(HistoryList).Where(row => row.DataContext is ClipboardEntry).ToArray();
            // The hidden source is a real layout slot, not a painted rectangle.
            // Keep that slot until the pointer crosses an adjacent card's midpoint.
            foreach (var row in rows)
            {
                if (row.DataContext is not ClipboardEntry entry) continue;
                ResetRecycledReorderMotion(row, entry.Id);
                double top = ReorderLayoutTop(row);
                if (entry.Id == reorderSource.Id && pointer.Y >= top - 3 && pointer.Y <= top + row.ActualHeight + 3)
                { reorderPointerValid = true; dragPreview?.Update(pointer, true); return; }
            }
            var underPointer = rows.FirstOrDefault(row => pointer.Y >= ReorderLayoutTop(row) && pointer.Y <= ReorderLayoutTop(row) + row.ActualHeight);
            if (underPointer?.DataContext is ClipboardEntry blocked && blocked.Id != reorderSource.Id && !CanReorder(reorderSource, blocked))
            { dragPreview?.Update(pointer, false); return; }
            var target = rows.Where(row => row.DataContext is ClipboardEntry item && CanReorder(reorderSource, item))
                .OrderBy(row => Math.Abs(pointer.Y - (ReorderLayoutTop(row) + row.ActualHeight / 2))).FirstOrDefault();
            if (target?.DataContext is not ClipboardEntry destination) { dragPreview?.Update(pointer, false); return; }
            reorderPointerValid = true;
            bool after = pointer.Y > ReorderLayoutTop(target) + target.ActualHeight / 2;
            int from = visibleEntries.IndexOf(reorderSource), targetIndex = visibleEntries.IndexOf(destination);
            int to = ReorderMoveIndex(from, targetIndex, after);
            if (from < 0 || to < 0 || from == to) { dragPreview?.Update(pointer, true); return; }
            MoveReorderPreview(from, to);
            reorderDestination = destination; reorderAfter = after;
            dragPreview?.Update(pointer, true);
        }

        private static int ReorderMoveIndex(int from, int target, bool after)
        {
            int slot = target + (after ? 1 : 0);
            return slot > from ? slot - 1 : slot;
        }
        private double ReorderLayoutTop(ListBoxItem row) => row.TranslatePoint(new Point(), HistoryList).Y -
            (reorderMotions.TryGetValue(row, out var state) ? state.Motion.Y : 0);

        private void MoveReorderPreview(int from, int to)
        {
            // FLIP: record actual pixels once, move the real source slot, then ease
            // neighboring cards from their previous pixels to their new layout.
            var before = RealizedReorderRows(HistoryList).Where(row => row.DataContext is ClipboardEntry)
                .ToDictionary(row => ((ClipboardEntry)row.DataContext).Id, row => row.TranslatePoint(new Point(), HistoryList).Y);
            ClearReorderMotions();
            double offset = historyScrollViewer?.VerticalOffset ?? 0;
            visibleEntries.Move(from, to);
            HistoryList.UpdateLayout();
            if (historyScrollViewer != null && Math.Abs(historyScrollViewer.VerticalOffset - offset) > .5)
            { historyScrollViewer.ScrollToVerticalOffset(offset); HistoryList.UpdateLayout(); }
            foreach (var row in RealizedReorderRows(HistoryList))
                if (row.DataContext is ClipboardEntry entry && entry.Id != reorderSource?.Id && before.TryGetValue(entry.Id, out double top))
                    AnimateReorderMotion(row, entry.Id, top - row.TranslatePoint(new Point(), HistoryList).Y);
        }
        private void RestoreReorderOrder(ClipboardEntry[] original)
        {
            for (int i = 0; i < original.Length; i++)
            {
                int current = visibleEntries.IndexOf(original[i]);
                if (current >= 0 && current != i) visibleEntries.Move(current, i);
            }
        }
        private static IEnumerable<ListBoxItem> RealizedReorderRows(DependencyObject parent)
        {
            for (int i = 0; i < VisualTreeHelper.GetChildrenCount(parent); i++)
            {
                var child = VisualTreeHelper.GetChild(parent, i);
                if (child is ListBoxItem item) yield return item;
                else foreach (var row in RealizedReorderRows(child)) yield return row;
            }
        }
        private void AnimateReorderMotion(ListBoxItem row, long id, double offset, int duration = 150)
        {
            if (Math.Abs(offset) < .5) return;
            var move = new TranslateTransform(); var original = row.RenderTransform;
            row.RenderTransform = new TransformGroup { Children = new TransformCollection { original, move } };
            reorderMotions[row] = (original, move, id);
            move.BeginAnimation(TranslateTransform.YProperty, new DoubleAnimation(offset, 0, TimeSpan.FromMilliseconds(duration))
                { EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut }, FillBehavior = FillBehavior.Stop });
        }
        private void ResetRecycledReorderMotion(ListBoxItem row, long id)
        {
            if (reorderMotions.TryGetValue(row, out var state) && state.Id != id) ResetReorderMotion(row);
        }
        private void ResetReorderMotion(ListBoxItem row)
        {
            if (!reorderMotions.Remove(row, out var state)) return;
            state.Motion.BeginAnimation(TranslateTransform.YProperty, null); row.RenderTransform = state.Original;
        }
        private void ClearReorderMotions()
        { foreach (var row in reorderMotions.Keys.ToArray()) ResetReorderMotion(row); }
        private void HistoryList_DragLeave(object sender, DragEventArgs e)
        {
            Point p = e.GetPosition(HistoryList);
            if (p.X < 0 || p.Y < 0 || p.X > HistoryList.ActualWidth || p.Y > HistoryList.ActualHeight)
            { reorderPointerValid = false; dragPreview?.Update(p, false); }
        }
        private void HistoryList_Drop(object sender, DragEventArgs e)
        {
            e.Handled = true;
            if (!dragLayoutActive || currentTab == HistoryTab.Trash || reorderSource == null ||
                e.Data.GetData(typeof(ClipboardEntry)) is not ClipboardEntry source || source.Id != reorderSource.Id) return;
            RefreshReorderTarget(e.GetPosition(HistoryList));
            if (!reorderPointerValid || reorderDestination == null) return;
            ReorderItem(source, reorderDestination, reorderAfter);
            reorderCommitted = true;
            e.Effects = DragDropEffects.Move;
        }
        private void RemoveDragPreview()
        {
            StopReorderClock(); StopReorderWheelCapture(); ClearReorderMotions();
            if (dragPreview != null && dragAdornerLayer != null) dragAdornerLayer.Remove(dragPreview);
            dragPreview = null; dragAdornerLayer = null;
        }
        private void QueueReorderWheel(int delta)
        {
            if (!dragLayoutActive || delta == 0 || historyScrollViewer == null) return;
            double lines = SystemParameters.WheelScrollLines;
            if (lines == 0) return;
            double step = lines < 0 ? historyScrollViewer.ViewportHeight * .85 : lines * 25;
            reorderWheelRemaining = Math.Clamp(reorderWheelRemaining - delta / 120d * step, -1200, 1200);
        }
        private static double ReorderEdgeSpeed(double y, double height)
        {
            const double edge = 44;
            if (y < 0 || y > height) return 0;
            return y < edge ? -650 * Math.Pow((edge - y) / edge, 2) :
                y > height - edge ? 650 * Math.Pow((y - height + edge) / edge, 2) : 0;
        }
        private static void OnReorderScrollClock(DependencyObject sender,DependencyPropertyChangedEventArgs e)
        { if(sender is MainWindow window && window.reorderClockRunning)window.AdvanceReorderScroll(); }
        private void StopReorderClock()
        { if(!reorderClockRunning)return; reorderClockRunning=false; BeginAnimation(ReorderScrollClockProperty,null); }
        private void AdvanceReorderScroll()
        {
            if (!dragLayoutActive || historyScrollViewer == null || !GetCursorPos(out var screen)) return;
            Point pointer = HistoryList.PointFromScreen(new Point(screen.X, screen.Y));
            long now = Stopwatch.GetTimestamp(); double dt = Math.Clamp((now - reorderLastTick) / (double)Stopwatch.Frequency, 0, .04); reorderLastTick = now;
            double wheel = reorderWheelRemaining * (1 - Math.Exp(-dt / .055)); reorderWheelRemaining -= wheel;
            double edge = pointer.X >= 0 && pointer.X <= HistoryList.ActualWidth ? ReorderEdgeSpeed(pointer.Y, HistoryList.ActualHeight) : 0;
            double destination = Math.Clamp(historyScrollViewer.VerticalOffset + wheel + edge * dt, 0, historyScrollViewer.ScrollableHeight);
            if (Math.Abs(destination - historyScrollViewer.VerticalOffset) > .1)
            {
                historyScrollViewer.ScrollToVerticalOffset(destination);
            }
            bool scrolling=Math.Abs(wheel)>.05 || edge!=0;
            if(!scrolling || (now-reorderLastSlotUpdate)/(double)Stopwatch.Frequency>=.05)
            { reorderLastSlotUpdate=now; RefreshReorderTarget(pointer); }
            else dragPreview?.Update(pointer,reorderPointerValid);
        }
        private sealed class DragPreviewAdorner : Adorner
        {
            private readonly ImageSource preview;
            private readonly double width, height;
            private Point pointer;
            private bool valid;
            public DragPreviewAdorner(UIElement adorned, ImageSource image, double cardWidth, double cardHeight) : base(adorned)
            { preview = image; width = cardWidth; height = cardHeight; IsHitTestVisible = false; ClipToBounds = true; }
            public void Update(Point mouse, bool validTarget)
            { if(pointer==mouse && valid==validTarget)return; pointer = mouse; valid = validTarget; InvalidateVisual(); }
            public Rect Bounds
            {
                get
                {
                    double w = width;
                    double h = height;
                    double x = Math.Clamp(pointer.X - w / 2, 0, Math.Max(0, AdornedElement.RenderSize.Width - w));
                    return new Rect(x, pointer.Y - Math.Min(h / 2, 70), w, h);
                }
            }
            protected override void OnRender(DrawingContext dc)
            {
                base.OnRender(dc);
                Rect rect = Bounds;
                dc.PushOpacity(valid ? .97 : .75);
                dc.DrawRoundedRectangle(new SolidColorBrush(Color.FromArgb(90, 0, 0, 0)), null, new Rect(rect.X + 3, rect.Y + 5, rect.Width, rect.Height), 13, 13);
                dc.DrawImage(preview, rect); dc.Pop();
            }
        }
    }
}
