using System;
using System.Runtime.InteropServices;
namespace ClipVault
{
    // Protects trusted-device keys on disk for the current Windows user.
    internal static class DeviceKeyProtection
    {
        private const int CRYPTPROTECT_UI_FORBIDDEN = 0x1;
        [StructLayout(LayoutKind.Sequential)]
        private struct DataBlob
        {
            public int cbData;
            public IntPtr pbData;
        }

        [DllImport("crypt32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool CryptProtectData(
            ref DataBlob dataIn, string? dataDescription, IntPtr optionalEntropy,
            IntPtr reserved, IntPtr promptStruct, int flags, out DataBlob dataOut);

        [DllImport("crypt32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool CryptUnprotectData(
            ref DataBlob dataIn, IntPtr description, IntPtr optionalEntropy,
            IntPtr reserved, IntPtr promptStruct, int flags, out DataBlob dataOut);

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern IntPtr LocalFree(IntPtr memory);

        internal static byte[] ProtectBytes(byte[] bytes) => Dpapi(bytes, encrypt: true);
        internal static byte[] UnprotectBytes(byte[] bytes) => Dpapi(bytes, encrypt: false);

        private static byte[] Dpapi(byte[] bytes, bool encrypt)
        {
            var input = new DataBlob { cbData = bytes.Length };
            input.pbData = Marshal.AllocHGlobal(bytes.Length);
            DataBlob output = default;
            try
            {
                Marshal.Copy(bytes, 0, input.pbData, bytes.Length);
                bool ok = encrypt
                    ? CryptProtectData(ref input, "ClipVault device keys", IntPtr.Zero,
                        IntPtr.Zero, IntPtr.Zero, CRYPTPROTECT_UI_FORBIDDEN, out output)
                    : CryptUnprotectData(ref input, IntPtr.Zero, IntPtr.Zero,
                        IntPtr.Zero, IntPtr.Zero, CRYPTPROTECT_UI_FORBIDDEN, out output);
                if (!ok) throw new System.ComponentModel.Win32Exception(Marshal.GetLastWin32Error());
                byte[] result = new byte[output.cbData];
                Marshal.Copy(output.pbData, result, 0, result.Length);
                return result;
            }
            finally
            {
                Marshal.FreeHGlobal(input.pbData);
                if (output.pbData != IntPtr.Zero) LocalFree(output.pbData);
            }
        }
    }
}
