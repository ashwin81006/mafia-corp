namespace MafiaCorp.Client.Views;

public partial class SplashPage : ContentPage
{
    private readonly Action _onCompleted;
    private bool _started;

    public SplashPage(Action onCompleted)
    {
        InitializeComponent();
        _onCompleted = onCompleted;
    }

    protected override async void OnAppearing()
    {
        base.OnAppearing();
        if (_started) return;
        _started = true;

        await SplashContainer.FadeToAsync(1.0, 450, Easing.CubicOut);
        await Task.Delay(850);
        await SplashContainer.FadeToAsync(0.0, 250, Easing.CubicIn);

        _onCompleted();
    }
}
