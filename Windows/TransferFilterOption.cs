using System.ComponentModel;
using System.Windows.Media;

namespace ClipVault
{
    public sealed class TransferFilterOption : INotifyPropertyChanged
    {
        public string Id { get; }
        private string title;
        public string Title { get => title; set { if(title==value)return;title=value;PropertyChanged?.Invoke(this,new PropertyChangedEventArgs(nameof(Title))); } }
        private int? count;
        public int? Count { get => count; set { if(count==value)return;count=value;PropertyChanged?.Invoke(this,new PropertyChangedEventArgs(nameof(Count))); } }
        public Geometry Glyph { get; }
        public Brush IconBackground { get; }
        public Brush IconInk { get; }
        public TransferFilterOption(string id,string caption,int? total)
        {
            Id=id;title=caption;count=total;
            string path=id switch {
                "upload"=>"M12,21 V4 M5,11 L12,4 L19,11",
                "download"=>"M12,3 V20 M5,13 L12,20 L19,13",
                "completed"=>"M5,12 L10,17 L19,7",
                "failed"=>"M6,6 L18,18 M18,6 L6,18",
                "cancelled"=>"M12,2 A10,10 0 1 1 12,22 A10,10 0 1 1 12,2 M5,19 L19,5",
                _=>"M3,5 H21 M6,12 H18 M10,19 H14"
            };
            Glyph=Geometry.Parse(path);Glyph.Freeze();
            IconBackground=id=="completed"?Brush("#287F58"):id=="failed"?Brush("#BB4355"):Brushes.Transparent;
            IconInk=id is "completed" or "failed"?Brushes.White:Brush("#8D85AC");
        }
        private static Brush Brush(string hex) { var value=new SolidColorBrush((Color)ColorConverter.ConvertFromString(hex));value.Freeze();return value; }
        public event PropertyChangedEventHandler? PropertyChanged;
    }
}
