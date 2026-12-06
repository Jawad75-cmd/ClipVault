using System;
using System.Collections.Generic;
using System.ComponentModel;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Animation;
namespace ClipVault
{
    public partial class MainWindow
    {
        private readonly Dictionary<ListBoxItem, (ClipboardEntry Item, PropertyChangedEventHandler Handler)> selectionVisualBindings = new();
        private void HistoryItem_Loaded(object sender, RoutedEventArgs e)
        {
            if (sender is not ListBoxItem row) return;
            row.DataContextChanged -= HistoryItem_DataContextChanged;
            row.DataContextChanged += HistoryItem_DataContextChanged;
            BindHistorySelectionVisual(row);
        }
        private void HistoryItem_Unloaded(object sender, RoutedEventArgs e)
        {
            if (sender is not ListBoxItem row) return;
            row.DataContextChanged -= HistoryItem_DataContextChanged;
            UnbindHistorySelectionVisual(row);
            ResetHistorySelectionVisual(row, false, false);
        }
        private void HistoryItem_DataContextChanged(object sender, DependencyPropertyChangedEventArgs e)
        {
            if (sender is ListBoxItem row) BindHistorySelectionVisual(row);
        }
        private void UnbindHistorySelectionVisual(ListBoxItem row)
        {
            if (selectionVisualBindings.Remove(row, out var binding)) binding.Item.PropertyChanged -= binding.Handler;
        }
        private void BindHistorySelectionVisual(ListBoxItem row)
        {
            UnbindHistorySelectionVisual(row);
            row.ApplyTemplate();
            var item = row.DataContext as ClipboardEntry;
            ResetHistorySelectionVisual(row, item?.IsSelected == true, false);
            if (item == null || !row.IsLoaded) return;
            PropertyChangedEventHandler handler = (_, args) =>
            {
                if (args.PropertyName == nameof(ClipboardEntry.IsSelected) && ReferenceEquals(row.DataContext, item))
                    ResetHistorySelectionVisual(row, item.IsSelected, true);
            };
            selectionVisualBindings[row] = (item, handler);
            item.PropertyChanged += handler;
        }
        private static void ResetHistorySelectionVisual(ListBoxItem row, bool selected, bool animate)
        {
            foreach (var (name, target) in new[] { ("SelectionTint", selected ? .06 : 0), ("SelectionOutline", selected ? 1d : 0) })
                if (row.Template?.FindName(name, row) is UIElement surface)
                {
                    double from = surface.Opacity;
                    surface.BeginAnimation(OpacityProperty, null);
                    surface.Opacity = target;
                    if (animate && SystemParameters.ClientAreaAnimation)
                        surface.BeginAnimation(OpacityProperty, new DoubleAnimation(from, target, TimeSpan.FromMilliseconds(180)) { FillBehavior = FillBehavior.Stop });
                }
            if (row.Template?.FindName("SelectionOffset", row) is TranslateTransform offset)
            {
                offset.BeginAnimation(TranslateTransform.XProperty, null); offset.X = 0;
                if (animate && SystemParameters.ClientAreaAnimation)
                    offset.BeginAnimation(TranslateTransform.XProperty, new DoubleAnimation(selected ? 2 : -2, 0, TimeSpan.FromMilliseconds(180)) { FillBehavior = FillBehavior.Stop });
            }
        }
    }
}
