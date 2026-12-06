using System;
using System.IO;
using System.Windows.Forms;

namespace ClipVault
{
    // This stays alive while MainWindow is hidden and owns the tray icon.
    internal sealed class TrayIconService : IDisposable
    {
        private readonly NotifyIcon icon;
        private readonly ContextMenuStrip menu;
        private readonly System.Drawing.Icon? ownedIcon;

        public TrayIconService(string applicationDirectory, Action show, Action sync, Action exit)
        {
            menu = new ContextMenuStrip();
            var open = new ToolStripMenuItem("Open ClipVault");
            open.Click += (_, _) => show();
            var syncNow = new ToolStripMenuItem("Sync Now");
            syncNow.Click += (_, _) => sync();
            var exitItem = new ToolStripMenuItem("Exit ClipVault");
            exitItem.Click += (_, _) => exit();
            menu.Items.Add(open);
            menu.Items.Add(syncNow);
            menu.Items.Add(new ToolStripSeparator());
            menu.Items.Add(exitItem);

            string iconPath = Path.Combine(applicationDirectory, "Assets", "ClipVault.ico");
            if (File.Exists(iconPath))
            {
                try { ownedIcon = new System.Drawing.Icon(iconPath); }
                catch (Exception) { /* Fall back to the default app icon. */ }
            }
            icon = new NotifyIcon
            {
                Icon = ownedIcon ?? System.Drawing.SystemIcons.Application,
                Text = "ClipVault - clipboard monitoring active",
                ContextMenuStrip = menu,
                Visible = true
            };
            icon.DoubleClick += (_, _) => show();
        }

        public void Dispose()
        {
            icon.Visible = false;
            icon.Dispose();
            menu.Dispose();
            ownedIcon?.Dispose();
        }
    }
}
