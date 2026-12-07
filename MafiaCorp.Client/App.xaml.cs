using MafiaCorp.Client.Views;

namespace MafiaCorp.Client
{
    public partial class App : Application
    {
        public App()
        {
            InitializeComponent();
        }

        protected override Window CreateWindow(IActivationState? activationState)
        {
            Window window;

            if (DeviceInfo.Platform == DevicePlatform.WinUI)
            {
                window = new Window();
                window.Page = new SplashPage(() =>
                {
                    MainThread.BeginInvokeOnMainThread(() =>
                    {
                        window.Page = new AppShell();
                    });
                });
            }
            else
            {
                window = new Window(new AppShell());
            }

            window.Title = "MafiaCorp";

#if WINDOWS
            window.HandlerChanged += (s, e) =>
            {
                if (window.Handler?.PlatformView is Microsoft.UI.Xaml.Window nativeWindow)
                {
                    var hwnd = WinRT.Interop.WindowNative.GetWindowHandle(nativeWindow);
                    var windowId = Microsoft.UI.Win32Interop.GetWindowIdFromWindow(hwnd);
                    var appWindow = Microsoft.UI.Windowing.AppWindow.GetFromWindowId(windowId);
                    appWindow.Title = "MafiaCorp";
                    var iconPath = Path.Combine(AppContext.BaseDirectory, "appicon.ico");
                    if (File.Exists(iconPath))
                    {
                        appWindow.SetIcon(iconPath);
                    }
                }
            };
#endif

            return window;
        }
    }
}
