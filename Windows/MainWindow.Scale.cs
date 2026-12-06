using System;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Media.Animation;
using System.Windows.Media;

namespace ClipVault
{
    public partial class MainWindow
    {
        public static readonly DependencyProperty DisplayInterfaceScaleProperty = DependencyProperty.Register(
            nameof(DisplayInterfaceScale), typeof(double), typeof(MainWindow),
            new PropertyMetadata(1d, (sender, args) =>
            {
                var window = (MainWindow)sender;
                window.uiScale = (double)args.NewValue;
                window.AppScaleTransform.ScaleX = window.uiScale;
                window.AppScaleTransform.ScaleY = window.uiScale;
                window.UpdateScaleLayout();
            }));

        public double DisplayInterfaceScale
        {
            get => (double)GetValue(DisplayInterfaceScaleProperty);
            set => SetValue(DisplayInterfaceScaleProperty, value);
        }

        public static readonly DependencyProperty DisplaySliderValueProperty = DependencyProperty.Register(
            nameof(DisplaySliderValue), typeof(double), typeof(MainWindow), new PropertyMetadata(100d));

        public double DisplaySliderValue
        {
            get => (double)GetValue(DisplaySliderValueProperty);
            set => SetValue(DisplaySliderValueProperty, value);
        }

        private bool interfaceScaleAnimating;
        private int interfaceScaleVersion;
        private bool settingScaleSlider, scaleThumbDragging;
        private static int SnapInterfaceScale(double value) =>
            Math.Clamp((int)Math.Round(value / 25, MidpointRounding.AwayFromZero) * 25, 75, 150);

        private void InitializeScaleSlider()
        {
            InterfaceScaleSlider.AddHandler(Thumb.DragStartedEvent, new DragStartedEventHandler((_, _) =>
            {
                scaleThumbDragging = true;
                BeginAnimation(DisplaySliderValueProperty, null);
                DisplaySliderValue = InterfaceScaleSlider.Value;
            }));
            InterfaceScaleSlider.AddHandler(Thumb.DragCompletedEvent, new DragCompletedEventHandler((_, e) =>
            {
                scaleThumbDragging = false;
                if (e.Canceled) RefreshSettingsButtonStates();
                else ApplyInterfaceScale(InterfaceScaleSlider.Value);
            }));
        }
        private void InterfaceScaleSlider_ValueChanged(object sender, RoutedPropertyChangedEventArgs<double> e)
        {
            if (ScaleValueText != null) ScaleValueText.Text = SnapInterfaceScale(e.NewValue) + "%";
            double from = DisplaySliderValue;
            BeginAnimation(DisplaySliderValueProperty, null);
            DisplaySliderValue = e.NewValue;
            if (!scaleThumbDragging && InterfaceScaleSlider?.IsLoaded == true && SystemParameters.ClientAreaAnimation)
                BeginAnimation(DisplaySliderValueProperty, MakeEaseAnimation(from, e.NewValue, 180));
            if (settingScaleSlider || scaleThumbDragging || InterfaceScaleSlider?.IsLoaded != true) return;
            ApplyInterfaceScale(e.NewValue);
        }
        private void ApplyInterfaceScale(double value)
        {
            int percent = SnapInterfaceScale(value);
            if (preferences.Scale == percent) return;
            StopMousePan(); StopSmoothScroll();
            preferences.Scale = percent;
            double from = DisplayInterfaceScale;
            double target = percent / 100d;
            int version = ++interfaceScaleVersion;
            interfaceScaleAnimating = true;
            BeginAnimation(DisplayInterfaceScaleProperty, null);
            DisplayInterfaceScale = target;
            if (!SystemParameters.ClientAreaAnimation)
            {
                interfaceScaleAnimating = false;
                UpdateScaleLayout();
            }
            else
            {
                // Animate the layout itself: viewport, wrapping and control sizes
                // follow the same scale clock, with no post-zoom reflow.
                var motion = MakeEaseAnimation(from, target, 240);
                motion.Completed += (_, _) =>
                {
                    if (version != interfaceScaleVersion) return;
                    interfaceScaleAnimating = false;
                    BeginAnimation(DisplayInterfaceScaleProperty, null);
                    UpdateScaleLayout();
                };
                BeginAnimation(DisplayInterfaceScaleProperty, motion);
            }
            RefreshSettingsButtonStates(); SavePreferences();
        }
    }
}
