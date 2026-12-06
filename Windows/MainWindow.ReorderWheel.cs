using System;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Threading;

namespace ClipVault
{
    public partial class MainWindow
    {
        // OLE's native drag loop can consume wheel messages before WPF sees them.
        // Capture only wheel input over this history viewport during our own drag.
        private delegate IntPtr ReorderMouseProc(int code, IntPtr message, IntPtr data);
        private ReorderMouseProc? reorderMouseProc;
        private IntPtr reorderWheelHook;
        private int pendingReorderWheel;
        private bool reorderWheelDispatchQueued;
        [StructLayout(LayoutKind.Sequential)]
        private struct ReorderMouseData
        {
            public NativePoint Position;
            public uint MouseData, Flags, Time;
            public UIntPtr ExtraInfo;
        }
        [DllImport("user32.dll", SetLastError = true)]
        private static extern IntPtr SetWindowsHookEx(int hook, ReorderMouseProc callback, IntPtr module, uint thread);
        [DllImport("user32.dll")]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool UnhookWindowsHookEx(IntPtr hook);
        [DllImport("user32.dll")]
        private static extern IntPtr CallNextHookEx(IntPtr hook, int code, IntPtr message, IntPtr data);
        [DllImport("kernel32.dll", CharSet = CharSet.Unicode)]
        private static extern IntPtr GetModuleHandle(string? name);
        private static int ReorderWheelDelta(uint data) => unchecked((short)(data >> 16));
        private void StartReorderWheelCapture()
        {
            reorderMouseProc = ReorderMouseHook;
            reorderWheelHook = SetWindowsHookEx(14, reorderMouseProc, GetModuleHandle(null), 0);
        }
        private IntPtr ReorderMouseHook(int code, IntPtr message, IntPtr data)
        {
            if (code >= 0 && message.ToInt64() == 0x020A && dragLayoutActive && GetForegroundWindow() == windowHandle)
            {
                var input = Marshal.PtrToStructure<ReorderMouseData>(data);
                Point point = HistoryList.PointFromScreen(new Point(input.Position.X, input.Position.Y));
                if (point.X >= 0 && point.X <= HistoryList.ActualWidth && point.Y >= 0 && point.Y <= HistoryList.ActualHeight)
                {
                    pendingReorderWheel += ReorderWheelDelta(input.MouseData);
                    if (!reorderWheelDispatchQueued)
                    {
                        reorderWheelDispatchQueued = true;
                        Dispatcher.BeginInvoke(new Action(() =>
                        {
                            int delta = pendingReorderWheel;
                            pendingReorderWheel = 0; reorderWheelDispatchQueued = false;
                            if (dragLayoutActive) QueueReorderWheel(delta);
                        }), DispatcherPriority.Input);
                    }
                    return new IntPtr(1);
                }
            }
            return CallNextHookEx(reorderWheelHook, code, message, data);
        }
        private void StopReorderWheelCapture()
        {
            if (reorderWheelHook != IntPtr.Zero) UnhookWindowsHookEx(reorderWheelHook);
            reorderWheelHook = IntPtr.Zero; reorderMouseProc = null;
            pendingReorderWheel = 0;
        }
    }
}
