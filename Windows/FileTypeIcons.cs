using System;
using System.IO;
using System.Collections.Generic;
using System.Windows.Media;

namespace ClipVault
{
    internal static class FileTypeIcons
    {
        internal sealed class Spec
        {
            public Geometry Geometry { get; }
            public Brush Background { get; }
            public Brush Foreground { get; }
            public string Label { get; }
            internal Spec(string path, string label, string color, string ink = "#FFFFFF")
            {
                Geometry = System.Windows.Media.Geometry.Parse(path); Geometry.Freeze();
                Background = new SolidColorBrush((Color)ColorConverter.ConvertFromString(color)); Background.Freeze();
                Foreground = new SolidColorBrush((Color)ColorConverter.ConvertFromString(ink)); Foreground.Freeze();
                Label = label;
            }
        }
        private static readonly Spec Video = new("M4,2 L14,2 L21,8 L21,22 L4,22 Z M14,2 L14,8 L21,8 M9,10 L17,14 L9,18 Z", "", "#7151C5");
        private static readonly Spec Audio = new("M4,2 L14,2 L21,8 L21,22 L4,22 Z M14,2 L14,8 L21,8 M10,18 L10,10 L17,8 L17,16 M10,10 L17,8 M6,18 L10,18 M13,16 L17,16", "", "#176E7A");
        private static readonly Spec Pdf = new("M4,2 L14,2 L21,8 L21,22 L4,22 Z M14,2 L14,8 L21,8", "PDF", "#B83A4B");
        private static readonly Spec Archive = new("M4,2 L14,2 L21,8 L21,22 L4,22 Z M14,2 L14,8 L21,8", "ZIP", "#93651B");
        private static readonly Spec Document = new("M4,2 L14,2 L21,8 L21,22 L4,22 Z M14,2 L14,8 L21,8", "DOC", "#315EA8");
        private static readonly Spec Sheet = new("M4,2 L14,2 L21,8 L21,22 L4,22 Z M14,2 L14,8 L21,8 M7,10 L18,10 L18,19 L7,19 Z M7,13 L18,13 M7,16 L18,16 M11,10 L11,19 M14,10 L14,19", "XLS", "#25734F");
        private static readonly Spec Slides = new("M4,2 L14,2 L21,8 L21,22 L4,22 Z M14,2 L14,8 L21,8", "PPT", "#AD512D");
        private static readonly Spec Code = new("M4,2 L14,2 L21,8 L21,22 L4,22 Z M14,2 L14,8 L21,8", "</>", "#5B529C");
        private static readonly Spec Image = new("M4,2 L14,2 L21,8 L21,22 L4,22 Z M14,2 L14,8 L21,8 M7,18 L11,13 L14,16 L16,14 L19,18 M8,10 L9,10", "", "#397B61");
        private static readonly Spec Text = new("M4,2 L14,2 L21,8 L21,22 L4,22 Z M14,2 L14,8 L21,8", "TXT", "#526174");
        private static readonly Spec App = new("M4,2 L14,2 L21,8 L21,22 L4,22 Z M14,2 L14,8 L21,8", "APP", "#5E5876");
        private static readonly Spec Font = new("M4,2 L14,2 L21,8 L21,22 L4,22 Z M14,2 L14,8 L21,8", "Aa", "#7E4F87");
        private static readonly Spec File = new("M4,2 L14,2 L21,8 L21,22 L4,22 Z M14,2 L14,8 L21,8 M8,12 L17,12 M8,16 L15,16", "", "#7055AF");
        private static readonly Spec Folder = new("M2,5 L9,5 L12,8 L22,8 L22,21 L2,21 Z M2,10 L22,10", "", "#DCA644", "#422900");
        private static readonly Dictionary<string, Spec> Types = new(StringComparer.OrdinalIgnoreCase)
        {
            [".mp4"] = Video,
            [".m4v"] = Video,
            [".mkv"] = Video,
            [".mov"] = Video,
            [".avi"] = Video,
            [".wmv"] = Video,
            [".webm"] = Video,
            [".flv"] = Video,
            [".mpg"] = Video,
            [".mpeg"] = Video,
            [".3gp"] = Video,
            [".ts"] = Video,
            [".mts"] = Video,
            [".m2ts"] = Video,
            [".vob"] = Video,
            [".ogv"] = Video,
            [".mp3"] = Audio,
            [".m4a"] = Audio,
            [".aac"] = Audio,
            [".wav"] = Audio,
            [".flac"] = Audio,
            [".ogg"] = Audio,
            [".opus"] = Audio,
            [".wma"] = Audio,
            [".aiff"] = Audio,
            [".aif"] = Audio,
            [".amr"] = Audio,
            [".mid"] = Audio,
            [".midi"] = Audio,
            [".pdf"] = Pdf,
            [".zip"] = Archive,
            [".rar"] = Archive,
            [".7z"] = Archive,
            [".tar"] = Archive,
            [".gz"] = Archive,
            [".gzip"] = Archive,
            [".bz2"] = Archive,
            [".xz"] = Archive,
            [".tgz"] = Archive,
            [".zst"] = Archive,
            [".cab"] = Archive,
            [".iso"] = Archive,
            [".dmg"] = Archive,
            [".doc"] = Document,
            [".docx"] = Document,
            [".odt"] = Document,
            [".rtf"] = Document,
            [".pages"] = Document,
            [".wpd"] = Document,
            [".xls"] = Sheet,
            [".xlsx"] = Sheet,
            [".xlsm"] = Sheet,
            [".xlsb"] = Sheet,
            [".ods"] = Sheet,
            [".csv"] = Sheet,
            [".tsv"] = Sheet,
            [".numbers"] = Sheet,
            [".ppt"] = Slides,
            [".pptx"] = Slides,
            [".pps"] = Slides,
            [".ppsx"] = Slides,
            [".odp"] = Slides,
            [".key"] = Slides,
            [".cs"] = Code,
            [".kt"] = Code,
            [".kts"] = Code,
            [".java"] = Code,
            [".js"] = Code,
            [".jsx"] = Code,
            [".tsx"] = Code,
            [".py"] = Code,
            [".html"] = Code,
            [".htm"] = Code,
            [".css"] = Code,
            [".scss"] = Code,
            [".json"] = Code,
            [".xml"] = Code,
            [".yaml"] = Code,
            [".yml"] = Code,
            [".sql"] = Code,
            [".sh"] = Code,
            [".ps1"] = Code,
            [".bat"] = Code,
            [".cmd"] = Code,
            [".c"] = Code,
            [".cpp"] = Code,
            [".h"] = Code,
            [".hpp"] = Code,
            [".go"] = Code,
            [".rs"] = Code,
            [".swift"] = Code,
            [".rb"] = Code,
            [".php"] = Code,
            [".vue"] = Code,
            [".svelte"] = Code,
            [".dart"] = Code,
            [".toml"] = Code,
            [".ini"] = Code,
            [".cfg"] = Code,
            [".conf"] = Code,
            [".ipynb"] = Code,
            [".png"] = Image,
            [".jpg"] = Image,
            [".jpeg"] = Image,
            [".jfif"] = Image,
            [".gif"] = Image,
            [".webp"] = Image,
            [".bmp"] = Image,
            [".tif"] = Image,
            [".tiff"] = Image,
            [".svg"] = Image,
            [".ico"] = Image,
            [".heic"] = Image,
            [".heif"] = Image,
            [".avif"] = Image,
            [".raw"] = Image,
            [".psd"] = Image,
            [".ai"] = Image,
            [".eps"] = Image,
            [".txt"] = Text,
            [".md"] = Text,
            [".markdown"] = Text,
            [".log"] = Text,
            [".srt"] = Text,
            [".vtt"] = Text,
            [".nfo"] = Text,
            [".exe"] = App,
            [".msi"] = App,
            [".msix"] = App,
            [".appx"] = App,
            [".apk"] = App,
            [".aab"] = App,
            [".app"] = App,
            [".deb"] = App,
            [".rpm"] = App,
            [".dll"] = App,
            [".so"] = App,
            [".bin"] = App,
            [".ttf"] = Font,
            [".otf"] = Font,
            [".woff"] = Font,
            [".woff2"] = Font,
            [".eot"] = Font,
        };
        internal static Spec For(string name, bool folder)
        {
            if (folder) return Folder;
            return Types.TryGetValue(Path.GetExtension(name), out var spec) ? spec : File;
        }
    }
}
