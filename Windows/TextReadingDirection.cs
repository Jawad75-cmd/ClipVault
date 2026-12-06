using System.Windows;

namespace ClipVault
{
    public static class TextReadingDirection
    {
        public static FlowDirection Detect(string? text)
        {
            foreach (char ch in text ?? "")
            {
                if (!char.IsLetter(ch)) continue;
                return ch is >= '\u0590' and <= '\u08FF' or >= '\uFB1D' and <= '\uFDFF' or >= '\uFE70' and <= '\uFEFF'
                    ? FlowDirection.RightToLeft : FlowDirection.LeftToRight;
            }
            return FlowDirection.LeftToRight;
        }
    }
}
