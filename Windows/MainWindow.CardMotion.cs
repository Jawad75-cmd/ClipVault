using System;
using System.Collections.Generic;
using System.Linq;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Documents;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Threading;

namespace ClipVault
{
    public partial class MainWindow
    {
        private sealed record CardImage(ClipboardEntry Item, ImageSource Image, Rect Bounds);
        private sealed record PinMotion(HistoryTab Tab, long Id, CardImage? Card, Dictionary<long, Point> Positions);
        private PinMotion? pendingPinMotion;

        private CardImage? CaptureVisibleCard(ClipboardEntry item)
        {
            if (HistoryList.ItemContainerGenerator.ContainerFromItem(item) is not ListBoxItem row ||
                row.ActualWidth <= 0 || row.ActualHeight <= 0) return null;
            Point origin = row.TranslatePoint(new Point(), HistoryList);
            var bounds = new Rect(origin, row.RenderSize);
            return bounds.IntersectsWith(new Rect(HistoryList.RenderSize))
                ? new CardImage(item, SnapshotItem(row), bounds) : null;
        }

        private Dictionary<long, Point> CardPositions()
        {
            var positions = new Dictionary<long, Point>();
            foreach (var row in RealizedReorderRows(HistoryList))
                if (row.DataContext is ClipboardEntry item)
                    positions[item.Id] = row.TranslatePoint(new Point(), HistoryList);
            return positions;
        }

        private HistoryTab? pendingHistoryRemovalTab;

        private async Task AnimateAndReloadHistoryRemovalAsync(IEnumerable<ClipboardEntry> entries, bool toTrash)
        {
            var tab = currentTab;
            await AnimateHistoryRemovalAsync(entries, toTrash);
            ReloadAfterHistoryRemoval(tab);
        }

        private void ReloadAfterHistoryRemoval(HistoryTab tab)
        {
            if (tab == currentTab) pendingHistoryRemovalTab = tab;
            LoadClipboardHistory();
        }

        private Dictionary<long, Point>? TakeHistoryRemovalPositions(HistoryTab tab)
        {
            if (pendingHistoryRemovalTab is not { } previousTab) return null;
            pendingHistoryRemovalTab = null;
            if (previousTab != tab || tabTransitionPending) return null;
            var positions = CardPositions();
            ClearReorderMotions();
            return positions;
        }

        private void AnimateHistoryShiftAfterReload(Dictionary<long, Point>? positions, int version)
        {
            if (positions == null || positions.Count == 0) return;
            _ = Dispatcher.BeginInvoke(new Action(() =>
            {
                if (exitRequested || version != historyLoadVersion || dragLayoutActive) return;
                HistoryList.UpdateLayout();
                foreach (var row in RealizedReorderRows(HistoryList))
                {
                    if (row.DataContext is not ClipboardEntry entry || !positions.TryGetValue(entry.Id, out var old))
                        continue;
                    double offset = old.Y - row.TranslatePoint(new Point(), HistoryList).Y;
                    AnimateReorderMotion(row, entry.Id, offset, 340);
                }
            }), DispatcherPriority.Loaded);
        }

        private async Task AnimateHistoryRemovalAsync(IEnumerable<ClipboardEntry> entries, bool toTrash)
        {
            var snapshots = entries.Select(CaptureVisibleCard).OfType<CardImage>().Take(16).ToArray();
            if (snapshots.Length == 0) return;
            Point trash = TrashTabButton.TranslatePoint(
                new Point(TrashTabButton.ActualWidth / 2, TrashTabButton.ActualHeight / 2), HistoryList);
            var animations = new List<Task>(snapshots.Length);
            foreach (var card in snapshots)
            {
                card.Item.IsReorderPlaceholder = true;
                Rect target = toTrash
                    ? new Rect(trash.X - 8, trash.Y - 8, 16, 16)
                    : new Rect(card.Bounds.X, card.Bounds.Y - 12, card.Bounds.Width, card.Bounds.Height);
                animations.Add(AnimateCardAsync(card, target, fade: true, duration: 460));
            }
            try { await Task.WhenAll(animations); }
            finally
            {
                foreach (var card in snapshots) card.Item.IsReorderPlaceholder = false;
            }
        }

        private async Task AnimateCardAsync(CardImage card, Rect target, bool fade, Action<double>? moveViewport = null, int duration = 260)
        {
            var layer = AdornerLayer.GetAdornerLayer(HistoryList);
            if (layer == null || exitRequested) return;
            var ghost = new CardMotionAdorner(HistoryList, card.Image, card.Bounds, target, fade) { MoveViewport = moveViewport };
            layer.Add(ghost);
            try
            {
                var completion = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
                var animation = MakeEaseAnimation(0, 1, duration);
                if (fade) animation.EasingFunction = new CubicEase { EasingMode = EasingMode.EaseInOut };
                animation.Completed += (_, _) => completion.TrySetResult(true);
                ghost.BeginAnimation(CardMotionAdorner.ProgressProperty, animation);
                await Task.WhenAny(completion.Task, Task.Delay(duration + 150));
                moveViewport?.Invoke(1);
            }
            finally { layer.Remove(ghost); }
        }

        private void AnimatePinAfterReload(int version)
        {
            if (pendingPinMotion is not { } motion) return;
            pendingPinMotion = null;
            Dispatcher.BeginInvoke(new Action(async () =>
            {
                if (exitRequested || version != historyLoadVersion || motion.Tab != currentTab) return;
                var item = visibleEntries.FirstOrDefault(entry => entry.Id == motion.Id);
                var viewer = FindScrollViewer(HistoryList);
                if (item == null || viewer == null || !HistoryList.Items.Contains(item)) return;
                double from = viewer.VerticalOffset;
                HistoryList.ScrollIntoView(item);
                HistoryList.UpdateLayout();
                if (HistoryList.ItemContainerGenerator.ContainerFromItem(item) is not ListBoxItem row) return;
                double destination = viewer.VerticalOffset;
                if (!item.IsPinned)
                {
                    double rowY = row.TranslatePoint(new Point(), viewer).Y;
                    destination = Math.Clamp(destination + rowY + row.ActualHeight / 2 - viewer.ViewportHeight / 2,
                        0, viewer.ScrollableHeight);
                    viewer.ScrollToVerticalOffset(destination);
                    HistoryList.UpdateLayout();
                }
                var target = new Rect(row.TranslatePoint(new Point(), HistoryList), row.RenderSize);
                double scrollDistance = destination - from;

                if (motion.Card != null && Math.Abs(scrollDistance) > .5)
                {
                    viewer.ScrollToVerticalOffset(from);
                    HistoryList.UpdateLayout();
                }
                foreach (var neighbor in RealizedReorderRows(HistoryList))
                {
                    if (neighbor.DataContext is not ClipboardEntry adjacent || adjacent.Id == motion.Id ||
                        !motion.Positions.TryGetValue(adjacent.Id, out var old)) continue;
                    double distance = old.Y - neighbor.TranslatePoint(new Point(), HistoryList).Y;
                    if (Math.Abs(distance) > .5) AnimateReorderMotion(neighbor, adjacent.Id, distance, 260);
                }
                if (motion.Card == null) return;
                item.IsReorderPlaceholder = true;
                try
                {
                    await AnimateCardAsync(motion.Card, target, fade: false, moveViewport: progress =>
                    {
                        if (version == historyLoadVersion && !smoothScrollActive && Math.Abs(scrollDistance) > .5)
                            viewer.ScrollToVerticalOffset(from + scrollDistance * progress);
                    });
                }
                finally { item.IsReorderPlaceholder = false; }
            }), DispatcherPriority.Loaded);
        }

        private sealed class CardMotionAdorner : Adorner
        {
            internal static readonly DependencyProperty ProgressProperty = DependencyProperty.Register(
                "Progress", typeof(double), typeof(CardMotionAdorner),
                new FrameworkPropertyMetadata(0d, FrameworkPropertyMetadataOptions.AffectsRender,
                    (sender, args) => ((CardMotionAdorner)sender).MoveViewport?.Invoke((double)args.NewValue)));

            internal Action<double>? MoveViewport { get; init; }

            private readonly ImageSource image;
            private readonly Rect from;
            private readonly Rect to;
            private readonly bool fade;

            internal CardMotionAdorner(UIElement adorned, ImageSource image, Rect from, Rect to, bool fade)
                : base(adorned)
            {
                this.image = image;
                this.from = from;
                this.to = to;
                this.fade = fade;
                IsHitTestVisible = false;
            }

            protected override void OnRender(DrawingContext context)
            {
                double progress = (double)GetValue(ProgressProperty);
                if (fade) context.PushOpacity(1 - progress);
                context.DrawImage(image, new Rect(
                    from.X + (to.X - from.X) * progress, from.Y + (to.Y - from.Y) * progress,
                    from.Width + (to.Width - from.Width) * progress, from.Height + (to.Height - from.Height) * progress));
                if (fade) context.Pop();
            }
        }
    }
}
