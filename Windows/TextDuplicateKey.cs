using System.Globalization;
using System.Text;

namespace ClipVault
{
    // Comparison only: never use this value as saved content or a wire digest.
    internal static class TextDuplicateKey
    {
        internal static string Normalize(string text)
        {
            var result = new StringBuilder(text.Length);
            bool pendingSpace = false;
            foreach (char character in text)
            {
                // Preserve line breaks, tabs, case and punctuation. Treat Unicode
                // spaces (including non-breaking spaces) like an ordinary space.
                if (char.GetUnicodeCategory(character) == UnicodeCategory.SpaceSeparator)
                {
                    pendingSpace = result.Length > 0;
                    continue;
                }
                if (pendingSpace) result.Append(' ');
                result.Append(character);
                pendingSpace = false;
            }
            return result.ToString();
        }
    }
}
