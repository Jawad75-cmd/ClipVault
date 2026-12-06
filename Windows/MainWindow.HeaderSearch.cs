using System;
using System.Globalization;
using System.Windows;
using System.Windows.Media;
using System.Windows.Threading;

namespace ClipVault
{
    public partial class MainWindow
    {
        private double HeaderSearchWidth()
        {
            double available = HeaderSearchHost.ActualWidth;
            if (TaglineText == null) return Math.Clamp(available - 175, 0, 260);

            var tagline = new FormattedText(TaglineText.Text, CultureInfo.CurrentUICulture,
                TaglineText.FlowDirection, new Typeface(TaglineText.FontFamily, TaglineText.FontStyle,
                    TaglineText.FontWeight, TaglineText.FontStretch), TaglineText.FontSize,
                Brushes.Transparent, VisualTreeHelper.GetDpi(TaglineText).PixelsPerDip);
            return Math.Clamp(available - Math.Max(AppNameText.FontSize * 5, Math.Ceiling(tagline.Width)) - 8, 0, 260);
        }

        private void UpdateHeaderSearchLayout()
        {
            bool narrow = HeaderSearchHost.ActualWidth < 235;
            TaglineText.FontSize = narrow ? 8.5 : 10;
            double width = HeaderSearchWidth();
            bool compact = width < 110;
            SearchPanel.Padding = new Thickness(compact ? 4 : 8, 0, compact ? 4 : 8, 0);
            CloseSearchButton.Visibility = compact ? Visibility.Collapsed : Visibility.Visible;
            SearchBox.FontSize = SearchHint.FontSize = compact ? 10 : 12;
            if (searchPanelOpen)
                SearchPanel.BeginAnimation(MaxWidthProperty, MakeEaseAnimation(Math.Min(SearchPanel.ActualWidth, width), width, 120));
        }

        private void UpdateSearchHint()
        {
            if (transferPopupOpen && transferHistoryOpen)
            {
                SearchHint.Text = T("Search transfer history", "ابحث في سجل التحويلات");
                return;
            }
            SearchHint.Text = currentTab switch
            {
                HistoryTab.Pictures => T("Search pictures", "بحث في الصور"),
                HistoryTab.Files => T("Search files", "بحث في الملفات"),
                HistoryTab.Trash => T("Search trash", "بحث في المحذوفات"),
                _ => T("Search text", "بحث في النصوص")
            };
        }

        private void ToggleSearchPanel(bool open)
        {
            if (searchPanelOpen == open) return;
            searchPanelOpen = open;
            int version = ++searchTransitionVersion;
            bool visible = SearchPanel.Visibility == Visibility.Visible;
            double width = visible ? SearchPanel.ActualWidth : 0;
            double opacity = visible ? SearchPanel.Opacity : 0;
            var slide = (TranslateTransform)SearchPanel.RenderTransform;
            double offset = visible ? slide.X : 0;
            if (open) SearchPanel.Visibility = Visibility.Visible;
            SearchPanel.IsHitTestVisible = open;
            var resize = MakeEaseAnimation(width, open ? HeaderSearchWidth() : 0, open ? 220 : 190);
            if (!open) resize.Completed += (_, _) => FinishHeaderSearchClose(version);
            SearchPanel.BeginAnimation(MaxWidthProperty, resize);
            SearchPanel.BeginAnimation(OpacityProperty, MakeEaseAnimation(opacity, open ? 1 : 0, open ? 190 : 160));
            slide.BeginAnimation(TranslateTransform.XProperty, MakeEaseAnimation(offset, 0, 210));
            if (open)
                Dispatcher.BeginInvoke(new Action(() =>
                {
                    if (searchPanelOpen && version == searchTransitionVersion) SearchBox.Focus();
                }), DispatcherPriority.Background);
            else SearchToggleButton.Focus();
        }

        private void FinishHeaderSearchClose(int version)
        {
            if (version != searchTransitionVersion || searchPanelOpen) return;
            SearchPanel.Visibility = Visibility.Collapsed;
            SearchPanel.BeginAnimation(MaxWidthProperty, null);
            SearchPanel.MaxWidth = 0;
            SearchBox.Clear();
        }

        private void HeaderSearchHost_SizeChanged(object sender, SizeChangedEventArgs e)
        {
            UpdateHeaderSearchLayout();
        }

        private void StopHeaderSearchAnimation()
        {
            ++searchTransitionVersion;
            SearchPanel.BeginAnimation(MaxWidthProperty, null);
            SearchPanel.BeginAnimation(OpacityProperty, null);
            if (SearchPanel.RenderTransform is TranslateTransform slide) slide.BeginAnimation(TranslateTransform.XProperty, null);
        }
    }
}
