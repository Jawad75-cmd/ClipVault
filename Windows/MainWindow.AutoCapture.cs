using System.Windows;

namespace ClipVault
{
    public partial class MainWindow
    {
        private void UpdateAutoCaptureSettings()
        {
            if (AutoCaptureTextCheckBox == null) return;
            AutoCaptureHeading.Text = T("Automatic capture", "الحفظ التلقائي");
            AutoCaptureDescription.Text = T("Choose what ClipVault saves when you copy. Pictures includes screenshots.",
                "اختر ما يحفظه ClipVault عند النسخ. تشمل الصور لقطات الشاشة.");
            AutoCaptureTextCheckBox.Content = T("Text", "النصوص");
            AutoCapturePicturesCheckBox.Content = T("Pictures", "الصور");
            AutoCaptureFilesCheckBox.Content = T("Files", "الملفات");
            AutoCaptureTextCheckBox.ToolTip = T("Automatically save copied text", "حفظ النصوص المنسوخة تلقائيًا");
            AutoCapturePicturesCheckBox.ToolTip = T("Automatically save copied pictures and screenshots", "حفظ الصور ولقطات الشاشة المنسوخة تلقائيًا");
            AutoCaptureFilesCheckBox.ToolTip = T("Automatically save copied files and folders", "حفظ الملفات والمجلدات المنسوخة تلقائيًا");
            AutoCaptureTextCheckBox.IsChecked = preferences.AutoCaptureText;
            AutoCapturePicturesCheckBox.IsChecked = preferences.AutoCapturePictures;
            AutoCaptureFilesCheckBox.IsChecked = preferences.AutoCaptureFiles;
        }

        private void AutoCapture_Click(object sender, RoutedEventArgs e)
        {
            preferences.AutoCaptureText = AutoCaptureTextCheckBox.IsChecked == true;
            preferences.AutoCapturePictures = AutoCapturePicturesCheckBox.IsChecked == true;
            preferences.AutoCaptureFiles = AutoCaptureFilesCheckBox.IsChecked == true;
            SavePreferences();
        }
    }
}
