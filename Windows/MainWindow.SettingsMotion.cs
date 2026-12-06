using System;
using System.Collections.Generic;
using System.Linq;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Media.Imaging;

namespace ClipVault
{
    public partial class MainWindow
    {
        private static bool IsInsideElement(DependencyObject? source, DependencyObject boundary)
        {
            while (source != null)
            {
                if (source == boundary) return true;
                source = source is Visual || source is System.Windows.Media.Media3D.Visual3D
                    ? VisualTreeHelper.GetParent(source) : LogicalTreeHelper.GetParent(source);
            }
            return false;
        }

        private Dictionary<string, Color[]> CaptureThemeColors()
        {
            var colors = new Dictionary<string, Color[]>();
            foreach (object key in Resources.Keys)
            {
                if (key is not string name) continue;
                if (Resources[key] is SolidColorBrush solid) colors[name] = new[] { solid.Color };
                else if (Resources[key] is GradientBrush gradient)
                    colors[name] = gradient.GradientStops.Select(stop => stop.Color).ToArray();
            }
            return colors;
        }

        private void AnimateThemeChange(IReadOnlyDictionary<string, Color[]> previous)
        {
            if (!SystemParameters.ClientAreaAnimation) return;
            ColorAnimation Transition(Color from, Color to) => new(from, to, System.TimeSpan.FromMilliseconds(220))
            {
                EasingFunction = new CubicEase { EasingMode = EasingMode.EaseInOut }
            };
            foreach (var (name, colors) in previous)
            {
                if (Resources[name] is SolidColorBrush solid && !solid.IsFrozen && colors.Length == 1)
                {
                    if (colors[0] != solid.Color)
                        solid.BeginAnimation(SolidColorBrush.ColorProperty, Transition(colors[0], solid.Color));
                }
                else if (Resources[name] is GradientBrush gradient && !gradient.IsFrozen &&
                    gradient.GradientStops.Count == colors.Length)
                {
                    for (int i = 0; i < colors.Length; i++)
                    {
                        var stop = gradient.GradientStops[i];
                        if (!stop.IsFrozen && colors[i] != stop.Color)
                            stop.BeginAnimation(GradientStop.ColorProperty, Transition(colors[i], stop.Color));
                    }
                }
            }
        }

        private Image? languageSurface;
        private Image? languageSettingsSurface;
        private EventHandler? languageRenderReady;
        private bool languageRefreshDeferred;
        private readonly List<(FrameworkElement Element, Rect Bounds)> languagePlacements = new();
        private readonly List<(FrameworkElement Element, Transform Previous, TranslateTransform Offset, int ZIndex)> languageMovements = new();
        private Visibility? languageHistoryVisibility;

        private void ClearLanguageSurface(bool refreshViews)
        {
            if (languageRenderReady != null)
            {
                CompositionTarget.Rendering -= languageRenderReady;
                languageRenderReady = null;
            }
            foreach (var movement in languageMovements)
            {
                movement.Offset.BeginAnimation(TranslateTransform.XProperty, null);
                movement.Offset.BeginAnimation(TranslateTransform.YProperty, null);
                movement.Element.RenderTransform = movement.Previous;
                Panel.SetZIndex(movement.Element, movement.ZIndex);
            }
            languageMovements.Clear();
            languagePlacements.Clear();
            if (languageSettingsSurface != null)
            {
                languageSettingsSurface.BeginAnimation(OpacityProperty, null);
                ContentRoot.Children.Remove(languageSettingsSurface);
                languageSettingsSurface.Source = null;
                languageSettingsSurface = null;
            }
            if (languageHistoryVisibility is { } visibility)
            {
                HistoryHost.Visibility = visibility;
                languageHistoryVisibility = null;
            }
            var surface = languageSurface;
            languageSurface = null;
            if (surface != null)
            {
                surface.BeginAnimation(OpacityProperty, null);
                ScaleHost.Children.Remove(surface);
                surface.Source = null;
            }
            bool deferred = languageRefreshDeferred;
            languageRefreshDeferred = false;
            if (refreshViews && deferred && !exitRequested)
            {
                LoadClipboardHistory();
                RefreshDatabaseStatsIfOpen();
            }
        }

        private void CaptureLanguageSurface()
        {
            if (!SystemParameters.ClientAreaAnimation || SettingsPanel.Visibility != Visibility.Visible ||
                ScaleHost.ActualWidth <= 0 || ScaleHost.ActualHeight <= 0)
            {
                ClearLanguageSurface(refreshViews: false);
                return;
            }
            try
            {
                // Remember actual on-screen positions, including an interrupted motion.
                // The rail and settings remain live vector controls throughout the slide.
                var placements = new[] { NavigationRail, SettingsPanel }.Select(element =>
                    (Element: (FrameworkElement)element, Bounds: element.TransformToAncestor(ScaleHost)
                        .TransformBounds(new Rect(element.RenderSize)))).ToArray();
                var bounds = AppHeader.TransformToAncestor(ScaleHost).TransformBounds(new Rect(AppHeader.RenderSize));
                var size = bounds.Size;
                var drawing = new DrawingVisual();
                using (var context = drawing.RenderOpen())
                    context.DrawRectangle(new VisualBrush(ScaleHost)
                    {
                        ViewboxUnits = BrushMappingMode.Absolute, Viewbox = bounds,
                        Stretch = Stretch.Fill
                    }, null, new Rect(size));
                var dpi = VisualTreeHelper.GetDpi(ScaleHost);
                var bitmap = new RenderTargetBitmap(
                    Math.Max(1, (int)Math.Ceiling(size.Width * dpi.DpiScaleX)),
                    Math.Max(1, (int)Math.Ceiling(size.Height * dpi.DpiScaleY)),
                    dpi.PixelsPerInchX, dpi.PixelsPerInchY, PixelFormats.Pbgra32);
                bitmap.Render(drawing);
                bitmap.Freeze();
                var panelBounds = placements.First(x => x.Element == SettingsPanel).Bounds;
                var panelDrawing = new DrawingVisual();
                using (var context = panelDrawing.RenderOpen())
                    context.DrawRectangle(new VisualBrush(SettingsPanel)
                    {
                        ViewboxUnits = BrushMappingMode.Absolute,
                        Viewbox = new Rect(SettingsPanel.RenderSize), Stretch = Stretch.Fill
                    }, null, new Rect(panelBounds.Size));
                var panelBitmap = new RenderTargetBitmap(
                    Math.Max(1, (int)Math.Ceiling(panelBounds.Width * dpi.DpiScaleX)),
                    Math.Max(1, (int)Math.Ceiling(panelBounds.Height * dpi.DpiScaleY)),
                    dpi.PixelsPerInchX, dpi.PixelsPerInchY, PixelFormats.Pbgra32);
                panelBitmap.Render(panelDrawing);
                panelBitmap.Freeze();
                // Capture the displayed header composite before removing an unfinished fade.
                ClearLanguageSurface(refreshViews: false);
                languagePlacements.AddRange(placements);
                // Old and new localized text share the same moving panel coordinates.
                // Keep this layer below the travelling rail, instead of covering it.
                languageSettingsSurface = new Image
                {
                    Source = panelBitmap, Margin = SettingsPanel.Margin,
                    FlowDirection = FlowDirection.LeftToRight, Stretch = Stretch.Fill,
                    IsHitTestVisible = false
                };
                Grid.SetColumn(languageSettingsSurface, 2);
                Panel.SetZIndex(languageSettingsSurface, 90);
                ContentRoot.Children.Add(languageSettingsSurface);
                languagePlacements.Add((languageSettingsSurface, panelBounds));
                languageSurface = new Image
                {
                    Source = bitmap, Width = size.Width, Height = size.Height,
                    HorizontalAlignment = HorizontalAlignment.Left, VerticalAlignment = VerticalAlignment.Top,
                    Margin = new Thickness(bounds.Left, bounds.Top, 0, 0),
                    FlowDirection = FlowDirection.LeftToRight, IsHitTestVisible = false
                };
                Panel.SetZIndex(languageSurface, 300);
                ScaleHost.Children.Add(languageSurface);
                // Do not expose the history underneath a moving settings panel.
                // Hidden retains its layout dimensions; no list geometry is rebuilt.
                languageHistoryVisibility = HistoryHost.Visibility;
                HistoryHost.Visibility = Visibility.Hidden;
                languageRefreshDeferred = true;
            }
            catch (Exception error)
            {
                ClearLanguageSurface(refreshViews: false);
                System.Diagnostics.Debug.WriteLine("Language transition snapshot failed: " + error);
            }
        }

        private void AnimateLanguageChange()
        {
            var surface = languageSurface;
            if (surface == null) return;
                // Subscribe before returning to the dispatcher: a Loaded callback runs
                // after a render pass and would expose one frame at the destination first.
                // Start the clock at a render boundary, after the mirrored layout is ready.
                // Never spend the first part of the fade measuring/rebuilding the new view.
                languageRenderReady = (_, _) =>
                {
                    CompositionTarget.Rendering -= languageRenderReady;
                    languageRenderReady = null;
                    if (languageSurface != surface) return;
                    foreach (var placement in languagePlacements)
                    {
                        var element = placement.Element;
                        if (VisualTreeHelper.GetParent(element) is not Visual parent) continue;
                        var inverse = parent.TransformToAncestor(ScaleHost).Inverse;
                        if (inverse == null) continue;
                        var current = element.TransformToAncestor(ScaleHost).TransformBounds(new Rect(element.RenderSize));
                        // Convert physical displacement back into parent coordinates, accounting
                        // for both RTL mirroring and interface/display scale.
                        var delta = inverse.Transform(placement.Bounds.TopLeft) - inverse.Transform(current.TopLeft);
                        var previous = element.RenderTransform;
                        var offset = new TranslateTransform(delta.X, delta.Y);
                        var transforms = new TransformGroup();
                        transforms.Children.Add(previous);
                        transforms.Children.Add(offset);
                        languageMovements.Add((element, previous, offset, Panel.GetZIndex(element)));
                        element.RenderTransform = transforms;
                        if (element == NavigationRail) Panel.SetZIndex(element, 100);
                        DoubleAnimation Slide(double from) => new(from, 0, TimeSpan.FromMilliseconds(300))
                        {
                            EasingFunction = new CubicEase { EasingMode = EasingMode.EaseInOut }
                        };
                        offset.BeginAnimation(TranslateTransform.XProperty, Slide(delta.X));
                        offset.BeginAnimation(TranslateTransform.YProperty, Slide(delta.Y));
                        if (element == languageSettingsSurface)
                            element.BeginAnimation(OpacityProperty, MakeEaseAnimation(1, 0, 300));
                    }
                    var fade = MakeEaseAnimation(surface.Opacity, 0, 300);
                    fade.Completed += (_, _) =>
                    {
                        if (languageSurface == surface) ClearLanguageSurface(refreshViews: true);
                    };
                    surface.BeginAnimation(OpacityProperty, fade);
                };
                CompositionTarget.Rendering += languageRenderReady;
        }

    }
}
