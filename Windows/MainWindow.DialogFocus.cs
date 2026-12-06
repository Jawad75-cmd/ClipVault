using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;

namespace ClipVault
{
    public partial class MainWindow
    {
        private IInputElement? dialogReturnFocus;
        private Button? dialogInitialButton;

        private bool HandleDialogKey(KeyEventArgs e)
        {
            if (DialogOverlay.Visibility != Visibility.Visible) return false;
            // Keep routing blocked throughout the closing fade, including held Enter.
            e.Handled = true;
            if (pendingDialog == null || e.IsRepeat) return true;
            if (e.Key == Key.Escape) { CloseAppDialog(false); return true; }
            if (e.Key == Key.Tab)
            {
                // There are two actions, so forward and reverse both wrap between them.
                var next = DialogCancelButton.Visibility != Visibility.Visible || Keyboard.FocusedElement == DialogCancelButton
                    ? DialogConfirmButton : DialogCancelButton;
                next.Focus();
                return true;
            }
            if ((e.Key == Key.Enter || e.Key == Key.Space) && Keyboard.Modifiers == ModifierKeys.None)
            {
                if (Keyboard.FocusedElement == DialogCancelButton) CloseAppDialog(false);
                else if (Keyboard.FocusedElement == DialogConfirmButton) CloseAppDialog(true);
                else dialogInitialButton?.Focus();
            }
            return true;
        }

        private void Window_PreviewGotKeyboardFocus(object sender, KeyboardFocusChangedEventArgs e)
        {
            if (DialogOverlay.Visibility != Visibility.Visible ||
                e.NewFocus == DialogConfirmButton || e.NewFocus == DialogCancelButton) return;
            e.Handled = true;
            dialogInitialButton?.Focus();
        }

        private void RestoreDialogFocus()
        {
            var previous = dialogReturnFocus;
            dialogReturnFocus = null;
            if (previous is UIElement element && element.IsVisible && element.IsEnabled && element.Focusable)
                Keyboard.Focus(element);
            else if (HistoryList.IsVisible && HistoryList.IsEnabled) HistoryList.Focus();
        }
    }
}
