using System;
using System.Collections.Generic;
using System.Globalization;
using System.Windows;
using System.Windows.Media;

namespace ClipVault
{
    // Fixed-size text surface. Recycled cards reuse the drawing instead of
    // wrapping and shaping the same preview again on every realization.
    public sealed class HistoryTextPreview : FrameworkElement
    {
        // Inherited from AppRoot so a scale change invalidates even recycled,
        // unchanged-width cards before they reuse their cached glyph drawings.
        public static readonly DependencyProperty InterfaceScaleProperty = DependencyProperty.RegisterAttached(
            "InterfaceScale", typeof(double), typeof(HistoryTextPreview),
            new FrameworkPropertyMetadata(1d, FrameworkPropertyMetadataOptions.Inherits |
                FrameworkPropertyMetadataOptions.AffectsRender));

        public static void SetInterfaceScale(DependencyObject element, double value) => element.SetValue(InterfaceScaleProperty, value);
        public static double GetInterfaceScale(DependencyObject element) => (double)element.GetValue(InterfaceScaleProperty);

        protected override void OnDpiChanged(DpiScale oldDpi, DpiScale newDpi)
        {
            base.OnDpiChanged(oldDpi, newDpi);
            InvalidateVisual();
        }

        public static readonly DependencyProperty TextProperty = DependencyProperty.Register(
            nameof(Text), typeof(string), typeof(HistoryTextPreview),
            new FrameworkPropertyMetadata("", FrameworkPropertyMetadataOptions.AffectsRender));
        public static readonly DependencyProperty ForegroundProperty = DependencyProperty.Register(
            nameof(Foreground), typeof(Brush), typeof(HistoryTextPreview),
            new FrameworkPropertyMetadata(Brushes.White, FrameworkPropertyMetadataOptions.AffectsRender));
        public static readonly DependencyProperty ReadingDirectionProperty = DependencyProperty.Register(
            nameof(ReadingDirection), typeof(FlowDirection), typeof(HistoryTextPreview),
            new FrameworkPropertyMetadata(FlowDirection.LeftToRight, FrameworkPropertyMetadataOptions.AffectsRender));
        public static readonly DependencyProperty TextAlignmentProperty = DependencyProperty.Register(
            nameof(TextAlignment), typeof(TextAlignment), typeof(HistoryTextPreview),
            new FrameworkPropertyMetadata(TextAlignment.Left, FrameworkPropertyMetadataOptions.AffectsRender));
        public static readonly DependencyProperty SourceClippedProperty = DependencyProperty.Register(
            nameof(SourceClipped), typeof(bool), typeof(HistoryTextPreview),
            new FrameworkPropertyMetadata(false, FrameworkPropertyMetadataOptions.AffectsRender));
        private static readonly DependencyPropertyKey IsLongPropertyKey = DependencyProperty.RegisterReadOnly(
            nameof(IsLong), typeof(bool), typeof(HistoryTextPreview), new PropertyMetadata(false));
        public static readonly DependencyProperty IsLongProperty = IsLongPropertyKey.DependencyProperty;

        public string Text { get => (string)GetValue(TextProperty); set => SetValue(TextProperty, value); }
        public Brush Foreground { get => (Brush)GetValue(ForegroundProperty); set => SetValue(ForegroundProperty, value); }
        public FlowDirection ReadingDirection { get => (FlowDirection)GetValue(ReadingDirectionProperty); set => SetValue(ReadingDirectionProperty, value); }
        public TextAlignment TextAlignment { get => (TextAlignment)GetValue(TextAlignmentProperty); set => SetValue(TextAlignmentProperty, value); }
        public bool SourceClipped { get => (bool)GetValue(SourceClippedProperty); set => SetValue(SourceClippedProperty, value); }
        public bool IsLong => (bool)GetValue(IsLongProperty);

        private record struct LayoutKey(string Text, double Width, double PixelsPerDip, FlowDirection Direction, Color Color, bool SourceClipped, TextAlignment Alignment);
        private record struct PreviewDrawing(DrawingGroup Drawing, bool Overflows);
        private static readonly Dictionary<LayoutKey, PreviewDrawing> Cache = new();
        private static readonly Queue<LayoutKey> CacheOrder = new();
        private static readonly Typeface Typeface = new("Segoe UI");

        protected override void OnRender(DrawingContext context)
        {
            base.OnRender(context);
            if (ActualWidth < 1) return;
            double dpi = VisualTreeHelper.GetDpi(this).PixelsPerDip * GetInterfaceScale(this);
            var key = new LayoutKey(Text ?? "", Math.Floor(ActualWidth * dpi) / dpi, dpi,
                ReadingDirection, (Foreground as SolidColorBrush)?.Color ?? Colors.White, SourceClipped, TextAlignment);
            if (!Cache.TryGetValue(key, out var preview))
            {
                var brush = new SolidColorBrush(key.Color);
                brush.Freeze();
                var text = new FormattedText(key.Text, CultureInfo.GetCultureInfo(
                    key.Direction == FlowDirection.LeftToRight ? "en-US" : "ar-EG"), key.Direction,
                    Typeface, 14, brush, null, TextFormattingMode.Ideal, dpi)
                {
                    MaxTextWidth = Math.Max(1, key.Width),
                    TextAlignment = key.Alignment,
                    MaxLineCount = key.SourceClipped ? 3 : 4,
                    LineHeight = 18,
                    Trimming = TextTrimming.CharacterEllipsis
                };
                double height = text.Height;
                bool overflows = height > 54.1;
                if (overflows)
                {
                    text.MaxLineCount = 3;
                    height = text.Height;
                }
                var drawing = new DrawingGroup();
                using (var drawingContext = drawing.Open())
                    drawingContext.DrawText(text, new Point(0, Math.Max(0, (ActualHeight - height) / 2)));
                // Anchor the rendered block to the UI side independently of the
                // paragraph's reading direction (Arabic remains correctly shaped).
                var ink = drawing.Bounds;
                if (!ink.IsEmpty)
                {
                    double x = key.Alignment == TextAlignment.Right ? key.Width - ink.Right : -ink.Left;
                    drawing.Transform = new TranslateTransform(x, 0);
                }
                drawing.Freeze();
                preview = new PreviewDrawing(drawing, overflows);
                // Keep warm previews when a new text/width fills the cache.
                // Clearing everything here makes the next scroll re-shape every card.
                if (Cache.Count >= 512) Cache.Remove(CacheOrder.Dequeue());
                Cache[key] = preview;
                CacheOrder.Enqueue(key);
            }
            context.DrawDrawing(preview.Drawing);
            bool isLong = SourceClipped || preview.Overflows;
            if (IsLong != isLong) SetValue(IsLongPropertyKey, isLong);
        }
    }
}
