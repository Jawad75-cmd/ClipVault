using System;
using System.Collections.Generic;
using System.Linq;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Shapes;
using System.Windows.Threading;

namespace ClipVault
{
    public partial class MainWindow
    {
        private sealed class TransferVisual
        {
            public Guid Id;
            public long Batch;
            public string Direction = "";
            public string Kind = "";
            public string Name = "";
            public string PeerName = "";
            public string Stage = "active";
            public long Bytes;
            public long Total;
            public double BytesPerSecond;
            public double SpeedSampleSeconds;
            public long SpeedSampleBytes;
            public TextBlock? SpeedLabel;
            public TextBlock? DetailsLabel;
            public TextBlock? TimeLabel;
            public Border? OutcomeIcon;
            public Path? OutcomeGlyph;
            public DateTime LastUpdate;
            public bool StopRequested;
            public FrameworkElement? ProgressContainer;
            public ProgressBar? Bar;
            public TextBlock? Summary;
            public TextBlock? StateLabel;
            public Border? StateBadge;
            public TextBlock? Percentage;
            public Button? StopButton;
            public FrameworkElement? Container;
        }

        private static readonly Brush TransferSuccessInk = MakeBrush(68,211,162);
        private static readonly Brush TransferFailureInk = MakeBrush(255,123,134);
        private static readonly Brush TransferCancelledInk = MakeBrush(247,191,104);
        private static readonly Brush TransferSuccessSurface = MakeBrush(40,127,88);
        private static readonly Brush TransferFailureSurface = MakeBrush(187,67,85);
        private static readonly Brush TransferSuccessLightInk = MakeBrush(21,121,79);
        private static readonly Brush TransferFailureLightInk = MakeBrush(183,50,68);
        private static readonly Brush TransferCancelledLightInk = MakeBrush(140,91,18);
        private bool transferStopAllConfirming;
        private readonly Dictionary<Guid, TransferVisual> transferVisuals = new();
        private readonly DispatcherTimer transfersHousekeepingTimer = new() { Interval = TimeSpan.FromSeconds(2) };
        private bool transferHousekeepingStarted;
        private long transferBatch;
        private int activePeerSessions;
        private void TrackPeerSession(bool started)
        {
            if (started && activePeerSessions == 0 && !HasActiveTransfers)
            {
                transferBatch++;
                PruneOldTransfers();
            }
            activePeerSessions = Math.Max(0, activePeerSessions + (started ? 1 : -1));
            UpdateTransferAggregate();
        }
        private bool HasActiveTransfers => transferVisuals.Values.Any(IsActiveTransfer);

        private void TrackPeerTransfer(PeerSyncService.TransferProgress progress)
        {
            if (Dispatcher.HasShutdownStarted) return;
            if (!transferHousekeepingStarted)
            {
                transferHousekeepingStarted = true;
                transfersHousekeepingTimer.Tick += (_, _) => PruneOldTransfers();
                transfersHousekeepingTimer.Start();
            }
            EnsureTransferHistory();
            if (!transferVisuals.TryGetValue(progress.TransferId, out var transfer))
            {
                // A new burst starts a new progress group instead of inheriting
                // the completed bytes and 100% of the previous burst.
                if (activePeerSessions == 0 && !HasActiveTransfers)
                {
                    transferBatch++;
                    PruneOldTransfers();
                }
                transfer = new TransferVisual
                {
                    Id = progress.TransferId, Batch = transferBatch, Direction = progress.Direction,
                    Kind = progress.Kind, Name = progress.Name, PeerName = progress.PeerName,
                    Total = Math.Max(0L, progress.TotalBytes)
                };
                transferVisuals.Add(transfer.Id, transfer);
                BuildTransferRow(transfer);
            }
            // Disallow stale progress callbacks from resurrecting terminal transfers.
            if (transfer.Stage != "active" && progress.Stage == "active") return;
            SampleTransferSpeed(transfer, progress.Bytes, progress.Elapsed, progress.Stage);
            bool terminalNow = progress.Stage is "completed" or "cancelled" or "failed";
            transfer.Stage = progress.Stage;
            transfer.Total = Math.Max(transfer.Total, progress.TotalBytes);
            transfer.Bytes = Math.Clamp(Math.Max(transfer.Bytes, progress.Bytes), 0L,
                Math.Max(0L, transfer.Total));
            transfer.LastUpdate = DateTime.UtcNow;
            UpdateTransferRow(transfer);
            if (terminalNow) SaveTransferHistory();
            UpdateTransferAggregate();
        }

        private void BuildTransferRow(TransferVisual entry)
        {
            BuildTransferCard(entry, Resources, IsArabic, StopIndividualTransfer_Click);
            TransferRows.Children.Add(entry.Container!);
        }

        private static string TransferPeerLabel(string raw, string fallback)
        {
            string clean = System.Text.RegularExpressions.Regex.Replace(raw ?? "", @"\b(?:\d{1,3}\.){3}\d{1,3}(?::\d+)?\b", "");
            clean = System.Text.RegularExpressions.Regex.Replace(clean, @"(?<![\w])(?:[0-9a-fA-F]{0,4}:){2,}[0-9a-fA-F]{0,4}(?:%\w+)?", "");
            clean = clean.Trim(' ', '(', ')', '[', ']', '-', ':', '·');
            return string.IsNullOrWhiteSpace(clean) ? fallback : clean;
        }

        private static void BuildTransferCard(TransferVisual entry, ResourceDictionary resources, bool arabic, RoutedEventHandler? stop)
        {
            string T(string english, string translated) => arabic ? translated : english;
            TextBlock Label(string value, double size, string resource = "ThemeMuted", bool bold = false)
            {
                var label = new TextBlock { Text = value, FontSize = size, FontWeight = bold ? FontWeights.SemiBold : FontWeights.Normal,
                    TextTrimming = TextTrimming.CharacterEllipsis, VerticalAlignment = VerticalAlignment.Center };
                label.SetResourceReference(TextBlock.ForegroundProperty, resource); return label;
            }
            var card = new Border { CornerRadius = new CornerRadius(15), Padding = new Thickness(14,12,14,10),
                Margin = new Thickness(0,0,0,8), BorderThickness = new Thickness(1), SnapsToDevicePixels = true,
                FlowDirection = arabic ? FlowDirection.RightToLeft : FlowDirection.LeftToRight };
            card.SetResourceReference(Border.BackgroundProperty, "ThemeCard");
            card.SetResourceReference(Border.BorderBrushProperty, "ThemeBorder");
            var body = new StackPanel(); card.Child = body;
            var header = new Grid();
            header.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            header.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            header.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            var spec = FileTypeIcons.For(entry.Name, entry.Kind == "Folder");
            var art = new Grid { Width = 24, Height = 24, FlowDirection = FlowDirection.LeftToRight };
            art.Children.Add(new Path { Data = spec.Geometry, Stroke = spec.Foreground, StrokeThickness = 1.6,
                StrokeStartLineCap = PenLineCap.Round, StrokeEndLineCap = PenLineCap.Round, StrokeLineJoin = PenLineJoin.Round });
            var lettering = new Canvas();
            var fit = new Viewbox { Width = 13.5, Height = 10, Stretch = Stretch.Uniform, StretchDirection = StretchDirection.DownOnly,
                Child = new TextBlock { Text = spec.Label, Foreground = spec.Foreground, FontSize = 6.7, FontWeight = FontWeights.Bold } };
            Canvas.SetLeft(fit, 5.75); Canvas.SetTop(fit, 10); lettering.Children.Add(fit); art.Children.Add(lettering);
            header.Children.Add(new Border { Width = 42, Height = 44, CornerRadius = new CornerRadius(11), Background = spec.Background,
                Margin = new Thickness(0,0,12,0), VerticalAlignment = VerticalAlignment.Center,
                Child = new Viewbox { Width = 32, Height = 32, Child = art } });
            var identity = new StackPanel { Margin = new Thickness(0,0,10,0), VerticalAlignment = VerticalAlignment.Center };
            var name = Label(entry.Name,14,"ThemeText",true); name.ToolTip = entry.Name;
            name.FlowDirection = TextReadingDirection.Detect(entry.Name);
            name.TextAlignment = arabic ? TextAlignment.Right : TextAlignment.Left;
            identity.Children.Add(name);
            string remote = TransferPeerLabel(entry.PeerName,T("Paired device","جهاز مقترن"));
            string local = Environment.MachineName;
            string route = entry.Direction == "upload" ? local + " → " + remote : remote + " → " + local;
            var routeLabel=Label(route,11);routeLabel.Margin=new Thickness(0,6,0,0);
            identity.Children.Add(routeLabel);
            Grid.SetColumn(identity,1); header.Children.Add(identity);
            var controls = new StackPanel { VerticalAlignment = VerticalAlignment.Center };
            entry.Percentage = Label("",13,"ThemeText",true); entry.Percentage.TextAlignment = TextAlignment.Center;
            controls.Children.Add(entry.Percentage);
            var square = new Path { Data = Geometry.Parse("M4,4 H16 V16 H4 Z"), Width = 10, Height = 10, Stretch = Stretch.Uniform, Fill = MakeBrush(255,123,134) };
            entry.StopButton = new Button { Content = square, Tag = entry.Id, Width = 34, Height = 32, MinHeight = 32,
                Padding = new Thickness(0), Margin = new Thickness(4,3,4,0), Style = (Style)resources["RoundButtonStyle"],
                ToolTip = T("Stop transfer", "إيقاف النقل") + ": " + entry.Name };
            System.Windows.Automation.AutomationProperties.SetName(entry.StopButton, entry.StopButton.ToolTip.ToString());
            if (stop != null) entry.StopButton.Click += stop;
            controls.Children.Add(entry.StopButton); Grid.SetColumn(controls,2); header.Children.Add(controls); body.Children.Add(header);
            var metadata=new Grid { Margin=new Thickness(0,10,0,2) };
            metadata.ColumnDefinitions.Add(new ColumnDefinition { Width=new GridLength(1,GridUnitType.Star) });
            metadata.ColumnDefinitions.Add(new ColumnDefinition { Width=GridLength.Auto });
            entry.Summary=Label("",12);metadata.Children.Add(entry.Summary);
            entry.TimeLabel=Label("",11);entry.TimeLabel.Margin=new Thickness(14,0,0,0);
            entry.TimeLabel.FlowDirection=FlowDirection.LeftToRight;
            Grid.SetColumn(entry.TimeLabel,1);metadata.Children.Add(entry.TimeLabel);body.Children.Add(metadata);
            entry.Bar = new ProgressBar { Minimum=0,Maximum=100,Value=0,Style=(Style)resources["TransferProgressStyle"],Margin=new Thickness(0,10,0,0) };
            entry.ProgressContainer=entry.Bar; body.Children.Add(entry.Bar);
            var footer = new Grid { Margin = new Thickness(0,4,0,0) };
            footer.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            footer.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1,GridUnitType.Star) });
            footer.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            entry.StateLabel=Label("",12,"ThemeMuted",true);
            var outcome=new StackPanel { Orientation=Orientation.Horizontal,VerticalAlignment=VerticalAlignment.Center };
            entry.OutcomeGlyph=new Path { Width=13,Height=13,Stretch=Stretch.Uniform,StrokeThickness=1.9,
                StrokeStartLineCap=PenLineCap.Round,StrokeEndLineCap=PenLineCap.Round };
            entry.OutcomeIcon=new Border { Width=24,Height=24,CornerRadius=new CornerRadius(12),Child=entry.OutcomeGlyph,Margin=new Thickness(0,0,7,0) };
            outcome.Children.Add(entry.OutcomeIcon);outcome.Children.Add(entry.StateLabel);
            entry.StateBadge=new Border { Child=outcome,VerticalAlignment=VerticalAlignment.Center };
            footer.Children.Add(entry.StateBadge);
            entry.SpeedLabel=Label("",11); entry.SpeedLabel.Margin=new Thickness(10,0,10,0); Grid.SetColumn(entry.SpeedLabel,1); footer.Children.Add(entry.SpeedLabel);
            entry.DetailsLabel=Label("",12); entry.DetailsLabel.TextWrapping=TextWrapping.Wrap; entry.DetailsLabel.Visibility=Visibility.Collapsed;
            entry.DetailsLabel.Margin=new Thickness(0,8,0,2);
            var detailsContent=new StackPanel { Orientation=Orientation.Horizontal,VerticalAlignment=VerticalAlignment.Center };
            var detailsTitle=Label(T("Details","تفاصيل"),12,"ThemeText",true);
            detailsTitle.VerticalAlignment=VerticalAlignment.Center;
            var detailsArrow=new Path { Data=Geometry.Parse("M2,3 L8,9 L14,3"),Width=16,Height=10,Stretch=Stretch.Uniform,
                StrokeThickness=2,StrokeStartLineCap=PenLineCap.Round,StrokeEndLineCap=PenLineCap.Round,StrokeLineJoin=PenLineJoin.Round,
                Margin=new Thickness(7,0,0,0),VerticalAlignment=VerticalAlignment.Center,RenderTransformOrigin=new Point(.5,.5),RenderTransform=new RotateTransform() };
            detailsArrow.SetResourceReference(Shape.StrokeProperty,"ThemeMuted");
            detailsContent.Children.Add(detailsTitle);detailsContent.Children.Add(detailsArrow);
            var more=new Button { Content=detailsContent,FontSize=12,Height=30,MinHeight=30,Padding=new Thickness(10,4,10,4),
                Style=(Style)resources["TransferHistoryActionStyle"] };
            bool detailsExpanded=false;
            more.Click += (_,_) => {
                detailsExpanded=!detailsExpanded;
                var arrowRotation=(RotateTransform)detailsArrow.RenderTransform;
                if(SystemParameters.ClientAreaAnimation)
                    arrowRotation.BeginAnimation(RotateTransform.AngleProperty,MakeEaseAnimation(arrowRotation.Angle,detailsExpanded?180:0,180));
                else { arrowRotation.BeginAnimation(RotateTransform.AngleProperty,null);arrowRotation.Angle=detailsExpanded?180:0; }
                var label=entry.DetailsLabel;
                if(detailsExpanded) label.Visibility=Visibility.Visible;
                if(SystemParameters.ClientAreaAnimation) {
                    double from=label.Opacity;
                    label.Opacity=detailsExpanded?1:0;
                    var fade=new System.Windows.Media.Animation.DoubleAnimation(from,detailsExpanded?1:0,TimeSpan.FromMilliseconds(180));
                    fade.Completed+=(_,_)=> { if(!detailsExpanded) label.Visibility=Visibility.Collapsed; };
                    label.BeginAnimation(OpacityProperty,fade);
                } else { label.Visibility=detailsExpanded?Visibility.Visible:Visibility.Collapsed;label.Opacity=1; }
            };
            Grid.SetColumn(more,2);footer.Children.Add(more);body.Children.Add(footer);body.Children.Add(entry.DetailsLabel);
            entry.Container=card;
            if(SystemParameters.ClientAreaAnimation) card.Loaded += (_,_) =>
                card.BeginAnimation(OpacityProperty,new System.Windows.Media.Animation.DoubleAnimation(.3,1,TimeSpan.FromMilliseconds(180)));
        }

        private static bool IsTerminalTransfer(TransferVisual entry) => entry.Stage is "completed" or "cancelled" or "failed";
        private static bool IsActiveTransfer(TransferVisual entry) => entry.Stage is "active" or "stopping";

        private void UpdateTransferRow(TransferVisual entry)
        {
            bool active = IsActiveTransfer(entry);
            bool stopping = entry.StopRequested || entry.Stage == "stopping";
            if (entry.ProgressContainer != null) entry.ProgressContainer.Visibility = active ? Visibility.Visible : Visibility.Collapsed;
            double percent = entry.Total == 0 ? 0 : Math.Clamp(100d * entry.Bytes / entry.Total, 0d, 100d);
            if (entry.Bar != null)
            {
                entry.Bar.BeginAnimation(ProgressBar.ValueProperty, null);
                entry.Bar.Value = percent;
            }
            if (entry.Percentage != null) entry.Percentage.Text = $"{percent:0}%";
            if (entry.Summary != null)
            {
                string bytes = $"{FormatBytes(entry.Bytes)} / {FormatBytes(entry.Total)}";
                entry.Summary.Text = active ? bytes : FormatBytes(entry.Total);
                entry.Summary.ToolTip = entry.Summary.Text;
            }
            if(entry.TimeLabel!=null) {
                entry.TimeLabel.Text=entry.LastUpdate.ToLocalTime().ToString("dd/MM/yy h:mm tt",System.Globalization.CultureInfo.InvariantCulture);
                entry.TimeLabel.Visibility=active?Visibility.Collapsed:Visibility.Visible;
            }
            if (entry.StateLabel != null) entry.StateLabel.Text = entry.Stage switch
            {
                "completed" => T("Completed", "مكتمل"), "cancelled" => T("Cancelled", "ملغى"),
                "failed" => T("Failed", "فشل"),
                _ when stopping => T("Stopping…", "جارٍ الإيقاف…"),
                _ => entry.Direction == "upload" ? T("Sending", "إرسال") : T("Receiving", "استقبال")
            };
            if (entry.SpeedLabel != null) {
                double rate=entry.BytesPerSecond;
                string eta="";
                if(active && !stopping && rate>0 && entry.Total>entry.Bytes) {
                    long seconds=(long)Math.Ceiling(Math.Min(int.MaxValue,(entry.Total-entry.Bytes)/rate));
                    eta=seconds>=60?T($"{seconds/60}m left",$"{seconds/60} د متبقية"):T($"{seconds}s left",$"{seconds} ث متبقية");
                }
                entry.SpeedLabel.Text=active && !stopping && rate>0 ? FormatBytes((long)Math.Clamp(rate,0,long.MaxValue))+"/s"+(eta.Length>0?" · "+eta:""):"";
            }
            if(entry.StateLabel!=null) {
                var themeInk=FindResource("ThemeText") as SolidColorBrush;
                bool light=themeInk!=null && themeInk.Color.R+themeInk.Color.G+themeInk.Color.B<384;
                entry.StateLabel.Foreground=entry.Stage=="completed"?(light?TransferSuccessLightInk:TransferSuccessInk):
                    entry.Stage=="failed"?(light?TransferFailureLightInk:TransferFailureInk):
                    entry.Stage=="cancelled"?(light?TransferCancelledLightInk:TransferCancelledInk):(Brush)FindResource("ThemeMuted");
                if(entry.StateLabel.Tag is string previous && previous!=entry.Stage && SystemParameters.ClientAreaAnimation)
                    entry.StateLabel.BeginAnimation(OpacityProperty,MakeEaseAnimation(.4,1,180));
                entry.StateLabel.Tag=entry.Stage;
            }
            if(entry.Percentage!=null) entry.Percentage.Visibility=active?Visibility.Visible:Visibility.Collapsed;
            if(entry.OutcomeIcon!=null && entry.OutcomeGlyph!=null) {
                entry.OutcomeIcon.Visibility=active?Visibility.Collapsed:Visibility.Visible;
                if(!Equals(entry.OutcomeIcon.Tag,entry.Stage)) {
                    entry.OutcomeIcon.Tag=entry.Stage;
                    bool cancelled=entry.Stage=="cancelled";
                    entry.OutcomeIcon.Background=cancelled?Brushes.Transparent:entry.Stage=="completed"?TransferSuccessSurface:TransferFailureSurface;
                    entry.OutcomeIcon.SetResourceReference(Border.BorderBrushProperty,"ThemeMuted");
                    entry.OutcomeIcon.BorderThickness=new Thickness(cancelled?1.6:0);
                    if(cancelled) entry.OutcomeGlyph.SetResourceReference(Shape.StrokeProperty,"ThemeMuted");
                    else entry.OutcomeGlyph.Stroke=Brushes.White;
                    entry.OutcomeGlyph.Data=Geometry.Parse(cancelled?"M4,20 L20,4":entry.Stage=="completed"?"M3,11 L9,17 L21,3":"M4,4 L20,20 M20,4 L4,20");
                }
            }
            if(entry.DetailsLabel!=null) entry.DetailsLabel.Text=entry.Name+"\n"+
                TransferPeerLabel(entry.PeerName,T("Paired device","جهاز مقترن"))+" · "+entry.StateLabel?.Text+"\n"+entry.Summary?.Text+"\n"+entry.TimeLabel?.Text;
            if (entry.StopButton != null)
            {
                entry.StopButton.IsEnabled = active && !stopping;
                entry.StopButton.Visibility = active ? Visibility.Visible : Visibility.Collapsed;
            }
        }

        private void UpdateTransferAggregate()
        {
            // A weighted sum of bytes, not the average of per-file percentages.
            // Separate transfer IDs eliminate the old alternating-bar glitch.
            var relevant = transferVisuals.Values.Where(x => x.Batch == transferBatch && x.Stage is "active" or "completed").ToArray();
            long total = relevant.Sum(x => x.Total);
            long moved = relevant.Sum(x => Math.Min(x.Total, x.Bytes));
            double pct = total == 0 ? 0 : Math.Clamp(moved * 100d / total, 0, 100);
            if (relevant.Length == 0 && transferVisuals.Values.Any(x => x.Batch == transferBatch && x.Stage == "completed")) pct = 100;
            string label = $"{pct:0}%";
            TransferFloatingPercent.Text = label;
            TransferRingProgress.Data = TransferRingGeometry(pct);
            int active = transferVisuals.Values.Count(IsActiveTransfer);
            TransferHeading.Text = transferHistoryOpen ? T("Transfer history", "سجل التحويلات") : T("Transfers", "عمليات النقل");
            TransferStopAllButton.Content = T("■ Stop all", "■ إيقاف الكل");
            TransferStopAllButton.IsEnabled = active > 0;
            TransferStopAllButton.Visibility = active > 0 && !transferHistoryOpen ? Visibility.Visible : Visibility.Collapsed;
            RefreshForceSyncState();
            UpdateTransferDirection();
        }

        private string transferDirection = "all";
        private string transferHistoryStatus = "all";
        private bool MatchesTransfer(TransferVisual row) => (transferDirection=="all" || row.Direction==transferDirection) &&
            (!transferHistoryOpen || (transferHistoryStatus=="all" || row.Stage==transferHistoryStatus) &&
                (string.IsNullOrWhiteSpace(SearchBox?.Text) ||
                 (row.Name+" "+row.PeerName+" "+row.Stage).Contains(SearchBox.Text.Trim(),StringComparison.OrdinalIgnoreCase)));
        private bool updatingTransferFilters;
        private void TransferFilter_SelectionChanged(object sender, SelectionChangedEventArgs e)
        {
            if(updatingTransferFilters || sender is not ComboBox { SelectedItem:TransferFilterOption option } selector) return;
            string choice=option.Id;
            StopTransferScrollMotion();
            if(ReferenceEquals(selector,TransferDirectionSelector)) transferDirection=choice;
            else transferHistoryStatus=choice;
            UpdateTransferDirection();
            if(SystemParameters.ClientAreaAnimation) TransferRows.BeginAnimation(OpacityProperty,MakeEaseAnimation(.5,1,180));
        }
        private void SetTransferFilterOptions(ComboBox selector, params (string Id,string Title,int? Count)[] options)
        {
            if(selector.Items.Count!=options.Length) {
                selector.Items.Clear();
                foreach(var option in options) selector.Items.Add(new TransferFilterOption(option.Id,option.Title,option.Count));
            }
            for(int i=0;i<options.Length;i++) if(selector.Items[i] is TransferFilterOption option) {
                option.Title=options[i].Title;option.Count=options[i].Count;
            }
            string choice=ReferenceEquals(selector,TransferDirectionSelector)?transferDirection:transferHistoryStatus;
            for(int i=0;i<selector.Items.Count;i++) if(selector.Items[i] is TransferFilterOption option && option.Id==choice) { selector.SelectedIndex=i;break; }
        }

        private static void SetTransferHistoryAction(Button button, string title, bool back, bool clear)
        {
            string key = title + back + clear;
            if (button.Content is StackPanel current && Equals(current.Tag, key)) return;
            var content = new StackPanel { Orientation = Orientation.Horizontal, Tag = key, VerticalAlignment = VerticalAlignment.Center };
            var icon = new Path { Width = 15, Height = 15, Stretch = Stretch.Uniform, StrokeThickness = 1.7,
                StrokeStartLineCap = PenLineCap.Round, StrokeEndLineCap = PenLineCap.Round, StrokeLineJoin = PenLineJoin.Round,
                Margin = new Thickness(0,0,7,0), Data = Geometry.Parse(clear ? "M4,7 H20 M9,4 H15 M6,7 L7,21 H17 L18,7 M10,11 V17 M14,11 V17" : back ? "M15,4 L7,12 L15,20" : "M4,4 V10 H10 M4,10 A9,9 0 1 1 4,16 M12,7 V12 L16,14") };
            icon.SetBinding(Shape.StrokeProperty, new System.Windows.Data.Binding("Foreground") { Source = button });
            content.Children.Add(icon);
            content.Children.Add(new TextBlock { Text = title, FontSize = 12, FontWeight = FontWeights.SemiBold, VerticalAlignment = VerticalAlignment.Center });
            button.Content = content;
        }

        private void UpdateTransferDirection()
        {
            if (TransferDirectionSelector == null) return;
            EnsureTransferHistory();
            UpdateSearchHint();
            int historyCount = transferVisuals.Values.Count(IsTransferHistory);
            if (TransferHistoryButton != null)
            {
                Grid.SetColumn(TransferHistoryButton,0);
                TransferHistoryButton.Visibility=transferHistoryOpen?Visibility.Visible:Visibility.Collapsed;
                Grid.SetColumn(ClearTransferHistoryButton, 3);
                SetTransferHistoryAction(TransferHistoryButton,T("Transfers","النقل"),true,false);
                SetTransferHistoryAction(ClearTransferHistoryButton, T("Clear History", "مسح السجل"), false, true);
                ClearTransferHistoryButton.Visibility = transferHistoryOpen ? Visibility.Visible : Visibility.Collapsed;
                ClearTransferHistoryButton.IsEnabled = historyCount > 0 && !clearingTransferHistory;
                TransferDirectionTabs.Visibility = Visibility.Visible;
                TransferStatusSelector.Visibility = transferHistoryOpen ? Visibility.Visible : Visibility.Collapsed;
                Grid.SetColumnSpan(TransferDirectionSelector,transferHistoryOpen?1:3);
                TransferFooter.Visibility = transferHistoryOpen ? Visibility.Collapsed : Visibility.Visible;
                TransferStopAllButton.Visibility = !transferHistoryOpen && HasActiveTransfers ? Visibility.Visible : Visibility.Collapsed;
                TransferHeading.Text = transferHistoryOpen ? T("Transfer history", "سجل التحويلات") : T("Transfers", "عمليات النقل");
                TransferRecentHeader.Content = T("View all ›", "عرض الكل ‹");
                TransferRecentLabel.Text=T("Recent history","السجل الأخير");
                TransferRecentEmptyText.Text=T("No saved transfers yet","لا توجد عمليات محفوظة بعد");
            }
            var filtered = transferVisuals.Values.Where(x=>transferHistoryOpen?IsTransferHistory(x):IsActiveTransfer(x)).ToArray();
            System.Windows.Automation.AutomationProperties.SetName(TransferDirectionSelector,T("Transfer direction","اتجاه النقل"));
            System.Windows.Automation.AutomationProperties.SetName(TransferStatusSelector,T("Transfer status","حالة النقل"));
            updatingTransferFilters=true;
            try {
                SetTransferFilterOptions(TransferDirectionSelector,
                    ("all",T("All","الكل"),filtered.Length),
                    ("upload",transferHistoryOpen?T("Sent","المرسلة"):T("Uploads","الرفع"),filtered.Count(x=>x.Direction=="upload")),
                    ("download",transferHistoryOpen?T("Received","المستلمة"):T("Downloads","التنزيل"),filtered.Count(x=>x.Direction=="download")));
                SetTransferFilterOptions(TransferStatusSelector,("all",T("All statuses","كل الحالات"),null),
                    ("completed",T("Completed","مكتمل"),null),("failed",T("Failed","فشل"),null),("cancelled",T("Cancelled","ملغى"),null));
            } finally { updatingTransferFilters=false; }
            var history=transferVisuals.Values.Where(IsTransferHistory).OrderByDescending(x=>x.LastUpdate).ToArray();
            var recent=history.Take(1).Select(x=>x.Id).ToHashSet();
            foreach(var entry in transferVisuals.Values) if(entry.Container!=null) {
                var parent=(!transferHistoryOpen && IsTransferHistory(entry))?TransferRecentRows:TransferRows;
                if(entry.Container.Parent!=parent) {
                    (entry.Container.Parent as Panel)?.Children.Remove(entry.Container);
                    parent.Children.Add(entry.Container);
                }
                bool show=transferHistoryOpen?IsTransferHistory(entry)&&MatchesTransfer(entry):
                    IsActiveTransfer(entry)?MatchesTransfer(entry):recent.Contains(entry.Id)&&IsTransferHistory(entry);
                entry.Container.Visibility=show?Visibility.Visible:Visibility.Collapsed;
            }
            int order=0;
            var historyParent=transferHistoryOpen?TransferRows:TransferRecentRows;
            foreach(var entry in history) if(entry.Container!=null && entry.Container.Parent==historyParent) {
                if(historyParent.Children.IndexOf(entry.Container)!=order) { historyParent.Children.Remove(entry.Container);historyParent.Children.Insert(order,entry.Container); }
                order++;
            }
            TransferRecentDock.Visibility=transferHistoryOpen?Visibility.Collapsed:Visibility.Visible;
            TransferRecentEmptyText.Visibility=history.Length==0?Visibility.Visible:Visibility.Collapsed;
            TransferRecentHeader.IsEnabled=history.Length>0;
            TransferSectionLabel.Text=transferHistoryOpen?T("Transfer history","سجل النقل"):T("Active transfers","العمليات الجارية");
            var live=transferVisuals.Values.Where(IsActiveTransfer).ToArray();
            double rate=live.Sum(x=>x.BytesPerSecond);
            TransferSummaryCard.Visibility=!transferHistoryOpen && live.Length>0?Visibility.Visible:Visibility.Collapsed;
            TransferSummaryText.Text=transferHistoryOpen?T($"{history.Length} saved transfers",$"{history.Length} عملية محفوظة"):
                T($"{live.Length} active transfers",$"{live.Length} عمليات نشطة")+" · "+FormatBytes(live.Sum(x=>Math.Max(0,x.Total-x.Bytes)))+T(" remaining"," متبقية")+
                (rate>0?" · "+FormatBytes((long)Math.Clamp(rate,0,long.MaxValue))+"/s":"");
            bool empty=!filtered.Any(MatchesTransfer);
            // Hide the underlying heading/scrollbar while the empty card fades in.
            TransferScrollViewer.Visibility=empty?Visibility.Collapsed:Visibility.Visible;
            TransferEmptyTitle.Text=transferHistoryOpen || live.Length>0?T("No matching transfers","لا توجد عمليات مطابقة"):T("No current transfers","لا توجد عمليات نقل حاليًا");
            TransferEmptyText.Text=transferHistoryOpen?T("Saved transfers appear here when they match your filters","تظهر العمليات المحفوظة هنا عندما تطابق الفلاتر"):
                live.Length>0?T("Choose another direction to see current transfers","اختر اتجاهًا آخر لعرض العمليات الحالية"):
                T("New transfers will appear here when you exchange content with your devices","ستظهر عمليات النقل الجديدة هنا أثناء تبادل المحتوى بين أجهزتك");
            var emptyVisibility=empty?Visibility.Visible:Visibility.Collapsed;
            if(TransferEmptyCard.Visibility!=emptyVisibility && empty && SystemParameters.ClientAreaAnimation)
                TransferEmptyCard.BeginAnimation(OpacityProperty,MakeEaseAnimation(0,1,180));
            TransferEmptyCard.Visibility=emptyVisibility;
        }

        // A half-circle from the LEFT midpoint through the TOP to the RIGHT midpoint.
        private static Geometry? TransferRingGeometry(double percent)
        {
            double fraction = Math.Clamp(percent / 100d, 0d, 1d);
            if (fraction <= 0.0001d) return null;
            double angle = Math.PI + Math.PI * fraction;
            var end = new Point(34 + 30 * Math.Cos(angle), 34 + 30 * Math.Sin(angle));
            var figure = new PathFigure { StartPoint = new Point(4, 34), IsClosed = false };
            figure.Segments.Add(new ArcSegment(end, new Size(30, 30), 0,
                false, SweepDirection.Clockwise, true));
            var geo = new PathGeometry();
            geo.Figures.Add(figure);
            geo.Freeze();
            return geo;
        }

        private void PruneOldTransfers()
        {
            foreach (var transfer in transferVisuals.Values.Where(x => x.Stage == "active" &&
                DateTime.UtcNow - x.LastUpdate > TimeSpan.FromSeconds(2)))
            {
                transfer.BytesPerSecond = 0;
                UpdateTransferRow(transfer);
            }
            if (transferVisuals.Count == 0 || activePeerSessions > 0 || HasActiveTransfers) return;
            UpdateTransferAggregate();
        }

        private void TransferFloatingButton_Click(object sender, RoutedEventArgs e)
        {
            PulseNavigationButton(TransferFloatingButton);
            SetTransferPopupOpen(true);
        }

        private void StopIndividualTransfer_Click(object sender, RoutedEventArgs e)
        {
            if (sender is Button { Tag: Guid id } && peerSync?.CancelTransfer(id) == true)
            {
                if (transferVisuals.TryGetValue(id, out var entry) && entry.StopButton != null)
                {
                    entry.StopRequested = true;
                    UpdateTransferRow(entry);
                    entry.StopButton.IsEnabled = false;
                    entry.StopButton.ToolTip = T("Stopping peer connection...", "جارٍ إيقاف اتصال الجهاز...");
                }
            }
        }
        private async void TransferStopAllButton_Click(object sender, RoutedEventArgs e)
        {
            if (!HasActiveTransfers || transferStopAllConfirming) return;
            transferStopAllConfirming=true;
            bool confirmed;
            try { confirmed=await ShowAppDialogAsync(T("Stop all transfers?","إيقاف جميع عمليات النقل؟"),
                T("Current transfers will be stopped. Saved transfer records and completed files will stay.","ستتوقف عمليات النقل الجارية. سيبقى السجل والملفات المكتملة محفوظة."),
                T("Stop all","إيقاف الكل"),destructive:true); }
            finally { transferStopAllConfirming=false; }
            if(!confirmed || !HasActiveTransfers) return;
            peerSync?.CancelAllTransfers();
            foreach (var entry in transferVisuals.Values.Where(IsActiveTransfer))
            {
                entry.StopRequested = true;
                UpdateTransferRow(entry);
            }
            TransferStopAllButton.IsEnabled = false;
        }
    }
}
