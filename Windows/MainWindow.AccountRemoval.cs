using System;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Text.Json;

namespace ClipVault
{
    public partial class MainWindow
    {
        // One-way cleanup for upgrades from builds with account login.
        // Never opens the old token or changes clipboard history / device keys.
        private void RemoveRetiredAccountState()
        {
            foreach (string name in new[] { "cloud-session.dat", "cloud-session.dat.tmp" })
            {
                try { File.Delete(Path.Combine(dataFolder, name)); }
                catch (Exception ex) { Debug.WriteLine("Retired account credential cleanup: " + ex.Message); }
            }
            try
            {
                if (!File.Exists(settingsPath)) return;
                using var json = JsonDocument.Parse(File.ReadAllText(settingsPath));
                if (json.RootElement.EnumerateObject().Any(property => property.Name.StartsWith("Cloud", StringComparison.OrdinalIgnoreCase)))
                    SavePreferences();
            }
            catch (Exception ex) { Debug.WriteLine("Retired account preferences cleanup: " + ex.Message); }
        }
    }
}
